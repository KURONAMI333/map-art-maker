package com.kuronami.mapartmaker.mapart;

import javax.imageio.ImageIO;
import java.awt.Image;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Optional;

/**
 * Downloads an image and scales it to a map-art canvas.
 *
 * <p>Runs on the server with a URL a player typed, so the guards here are load-bearing:
 * scheme allow-list, private-address rejection, byte cap and timeout.
 */
public final class ImageFetcher {

    public static final int MAX_BYTES = 8 * 1024 * 1024;
    public static final Duration TIMEOUT = Duration.ofSeconds(10);
    public static final String USER_AGENT =
            "MapArtMaker/1.0.1 (+https://www.curseforge.com/minecraft/mc-mods/map-art-maker)";
    public static final String ACCEPT = "image/png, image/jpeg, image/gif, image/bmp, image/*;q=0.8";

    static final int MAX_REDIRECTS = 5;
    static final int MAX_RETRIES = 2;
    static final Duration MAX_RETRY_DELAY = Duration.ofSeconds(5);
    static final Duration DEFAULT_INITIAL_BACKOFF = Duration.ofSeconds(1);
    static final Duration TOTAL_TIMEOUT = Duration.ofSeconds(30);

    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(TIMEOUT)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    private ImageFetcher() {
    }

    /** Test seam so retry/backoff timing can be checked without sleeping for real. */
    @FunctionalInterface
    interface Sleeper {
        void sleep(Duration delay) throws InterruptedException;
    }

    /** Thrown for every rejection a player could cause, so callers can surface the text verbatim. */
    public static class FetchException extends Exception {
        private final int statusCode;

        public FetchException(String message) {
            this(message, -1);
        }

        public FetchException(String message, int statusCode) {
            super(message);
            this.statusCode = statusCode;
        }

        /** The HTTP status that ended the fetch, or -1 when the failure was not an HTTP response. */
        public int statusCode() {
            return statusCode;
        }

        public boolean isRateLimited() {
            return statusCode == 429;
        }
    }

    /**
     * @param allowPrivateHosts set from config when an operator deliberately serves images from the LAN
     * @return ARGB pixels, row-major, exactly {@code tilesX*128} by {@code tilesY*128}
     */
    public static int[] fetchScaled(String url, int tilesX, int tilesY, boolean allowPrivateHosts)
            throws FetchException {
        return fetchScaled(url, tilesX, tilesY, allowPrivateHosts, CLIENT, Clock.systemUTC(),
                delay -> Thread.sleep(delay.toMillis()));
    }

    static int[] fetchScaled(String url, int tilesX, int tilesY, boolean allowPrivateHosts,
                             HttpClient client, Clock clock, Sleeper sleeper) throws FetchException {
        URI uri = parse(url);
        guardHost(uri, allowPrivateHosts);

        byte[] body = download(uri, allowPrivateHosts, client, clock, sleeper);
        BufferedImage source = decode(body);
        return scaleToPixels(source, tilesX * MapArtService.TILE, tilesY * MapArtService.TILE);
    }

    private static URI parse(String url) throws FetchException {
        URI uri;
        try {
            uri = URI.create(url.trim());
        } catch (IllegalArgumentException e) {
            throw new FetchException("that does not look like a URL");
        }
        return validateSchemeAndHost(uri);
    }

    private static URI validateSchemeAndHost(URI uri) throws FetchException {
        String scheme = uri.getScheme();
        if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
            throw new FetchException("only http and https links are supported");
        }
        if (uri.getHost() == null) {
            throw new FetchException("that URL has no host");
        }
        return uri;
    }

    private static void guardHost(URI uri, boolean allowPrivateHosts) throws FetchException {
        if (allowPrivateHosts) {
            return;
        }
        InetAddress[] addresses;
        try {
            addresses = InetAddress.getAllByName(uri.getHost());
        } catch (UnknownHostException e) {
            throw new FetchException("could not resolve " + uri.getHost());
        }
        for (InetAddress address : addresses) {
            if (isBlockedAddress(address)) {
                throw new FetchException("links to private addresses are blocked");
            }
        }
    }

    static boolean isBlockedAddress(InetAddress address) {
        if (address.isLoopbackAddress() || address.isSiteLocalAddress() || address.isLinkLocalAddress()
                || address.isAnyLocalAddress() || address.isMulticastAddress()) {
            return true;
        }
        byte[] raw = address.getAddress();
        if (raw.length == 4) {
            int b0 = raw[0] & 0xFF;
            int b1 = raw[1] & 0xFF;
            // Carrier-grade NAT (RFC 6598: 100.64.0.0/10).
            return b0 == 100 && (b1 & 0xC0) == 64;
        }
        if (raw.length == 16) {
            // IPv6 Unique Local Address (RFC 4193: fc00::/7).
            if ((raw[0] & 0xFE) == 0xFC) {
                return true;
            }
            // IPv4-mapped IPv6 (::ffff:0:0/96): inspect the embedded IPv4 address as well.
            boolean ipv4Mapped = true;
            for (int i = 0; i < 10; i++) {
                if (raw[i] != 0) {
                    ipv4Mapped = false;
                    break;
                }
            }
            if (ipv4Mapped && (raw[10] & 0xFF) == 0xFF && (raw[11] & 0xFF) == 0xFF) {
                byte[] v4 = {raw[12], raw[13], raw[14], raw[15]};
                try {
                    return isBlockedAddress(InetAddress.getByAddress(v4));
                } catch (UnknownHostException ignored) {
                    return true;
                }
            }
        }
        return false;
    }

    static byte[] download(URI uri, boolean allowPrivateHosts, HttpClient client, Clock clock, Sleeper sleeper)
            throws FetchException {
        java.time.Instant deadline = clock.instant().plus(TOTAL_TIMEOUT);
        for (int attempt = 0; ; attempt++) {
            Duration retryDelay = null;
            URI current = uri;
            int redirects = 0;
            while (true) {
                Duration remaining = Duration.between(clock.instant(), deadline);
                if (remaining.isZero() || remaining.isNegative()) {
                    throw new FetchException("could not download that image");
                }
                Duration reqTimeout = remaining.compareTo(TIMEOUT) < 0 ? remaining : TIMEOUT;
                HttpRequest request = HttpRequest.newBuilder(current)
                        .timeout(reqTimeout)
                        .header("User-Agent", USER_AGENT)
                        .header("Accept", ACCEPT)
                        .GET()
                        .build();
                try {
                    HttpResponse<InputStream> response =
                            client.send(request, HttpResponse.BodyHandlers.ofInputStream());
                    try (InputStream in = response.body()) {
                        int status = response.statusCode();
                        if (isRedirect(status)) {
                            String location = response.headers().firstValue("Location").orElse(null);
                            if (location == null || location.isBlank()) {
                                throw new FetchException("the server answered " + status, status);
                            }
                            redirects++;
                            if (redirects > MAX_REDIRECTS) {
                                throw new FetchException("too many redirects");
                            }
                            URI next;
                            try {
                                next = current.resolve(location.trim());
                            } catch (IllegalArgumentException e) {
                                throw new FetchException("that does not look like a URL");
                            }
                            validateSchemeAndHost(next);
                            if ("https".equalsIgnoreCase(current.getScheme())
                                    && "http".equalsIgnoreCase(next.getScheme())) {
                                throw new FetchException("blocked insecure redirect");
                            }
                            guardHost(next, allowPrivateHosts);
                            current = next;
                            continue;
                        }
                        if (status == 429 || status == 503) {
                            if (attempt < MAX_RETRIES) {
                                Optional<Duration> retryAfter = parseRetryAfter(
                                        response.headers().firstValue("Retry-After").orElse(null), clock);
                                if (retryAfter.isPresent()) {
                                    if (retryAfter.get().compareTo(MAX_RETRY_DELAY) > 0) {
                                        // Waiting this long would hold one of the shared download threads
                                        // hostage; fail fast and let the player decide when to retry.
                                        throw failureFor(status);
                                    }
                                    retryDelay = retryAfter.get();
                                } else {
                                    Duration backoff = DEFAULT_INITIAL_BACKOFF.multipliedBy(1L << attempt);
                                    retryDelay = backoff.compareTo(MAX_RETRY_DELAY) > 0
                                            ? MAX_RETRY_DELAY
                                            : backoff;
                                }
                                Duration left = Duration.between(clock.instant(), deadline);
                                if (left.compareTo(retryDelay) <= 0) {
                                    throw failureFor(status);
                                }
                                break;
                            }
                            throw failureFor(status);
                        }
                        if (status / 100 != 2) {
                            throw new FetchException("the server answered " + status, status);
                        }
                        return readCapped(in, clock, deadline);
                    }
                } catch (IOException e) {
                    throw new FetchException("could not download that image");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new FetchException("the download was interrupted");
                }
            }

            try {
                if (!retryDelay.isZero()) {
                    sleeper.sleep(retryDelay);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new FetchException("the download was interrupted");
            }
        }
    }

    private static boolean isRedirect(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    private static FetchException failureFor(int status) {
        if (status == 429) {
            return new FetchException("the image host is rate-limiting requests (429)", 429);
        }
        return new FetchException("the server answered " + status, status);
    }

    /**
     * Parses a {@code Retry-After} value: either RFC 9110 {@code delay-seconds} ({@code 1*DIGIT})
     * or an HTTP-date. Returns an empty optional when the header is absent or malformed so the
     * caller falls back to exponential backoff.
     */
    static Optional<Duration> parseRetryAfter(String headerValue, Clock clock) {
        if (headerValue == null || headerValue.isBlank()) {
            return Optional.empty();
        }
        String value = headerValue.trim();
        if (isAsciiDigits(value)) {
            try {
                return Optional.of(Duration.ofSeconds(Long.parseLong(value)));
            } catch (NumberFormatException overflow) {
                // Unbounded digit string means an astronomically long wait; report above cap so
                // callers fail fast instead of falling back to short retries.
                return Optional.of(MAX_RETRY_DELAY.plusSeconds(1));
            }
        }
        try {
            ZonedDateTime when = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME);
            Duration delay = Duration.between(clock.instant(), when.toInstant());
            if (delay.isNegative() || delay.isZero()) {
                return Optional.of(Duration.ZERO);
            }
            return Optional.of(delay);
        } catch (DateTimeParseException e) {
            return Optional.empty();
        }
    }

    private static boolean isAsciiDigits(String value) {
        if (value.isEmpty()) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    /** Reads at most {@link #MAX_BYTES} before {@code deadline} so a slow or huge file cannot tie up the server. */
    private static byte[] readCapped(InputStream in, Clock clock, java.time.Instant deadline)
            throws IOException, FetchException {
        byte[] buffer = new byte[8192];
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        int total = 0;
        int read;
        while ((read = in.read(buffer)) != -1) {
            if (!clock.instant().isBefore(deadline)) {
                throw new FetchException("could not download that image");
            }
            total += read;
            if (total > MAX_BYTES) {
                throw new FetchException("that image is larger than " + (MAX_BYTES / (1024 * 1024)) + " MB");
            }
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private static BufferedImage decode(byte[] body) throws FetchException {
        try {
            BufferedImage image = decodeRaw(body);
            if (image == null) {
                throw new FetchException("that link is not an image file");
            }
            return image;
        } catch (IOException e) {
            throw new FetchException("that image could not be read");
        }
    }

    /**
     * The bare decode call, shared with the file-drop path ({@code LocalMapArtEncoder}) so a
     * dropped file and a URL to the identical image decode through the exact same call.
     *
     * @return null if the bytes are not a format {@link ImageIO} recognises
     */
    static BufferedImage decodeRaw(byte[] body) throws IOException {
        return ImageIO.read(new ByteArrayInputStream(body));
    }

    /** Bilinear downscale into an ARGB array. Package-private so tests can drive it without the network. */
    static int[] scaleToPixels(BufferedImage source, int width, int height) {
        BufferedImage canvas = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        java.awt.Graphics2D g = canvas.createGraphics();
        try {
            g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION,
                    java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.drawImage(source.getScaledInstance(width, height, Image.SCALE_SMOOTH), 0, 0, null);
        } finally {
            g.dispose();
        }
        int[] pixels = new int[width * height];
        canvas.getRGB(0, 0, width, height, pixels, 0, width);
        return pixels;
    }
}
