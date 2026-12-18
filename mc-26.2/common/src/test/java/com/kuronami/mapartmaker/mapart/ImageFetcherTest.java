package com.kuronami.mapartmaker.mapart;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ImageFetcherTest {

    private static final Clock FIXED_CLOCK =
            Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);

    private HttpServer server;
    private HttpClient client;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    private String url(String path) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + path;
    }

    private void handle(String path, HttpHandler handler) {
        server.createContext(path, handler);
    }

    private static void respond(HttpExchange exchange, int status, byte[] body) throws IOException {
        if (body == null) {
            exchange.sendResponseHeaders(status, -1);
        } else {
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
        }
        exchange.close();
    }

    private static void respondPng(HttpExchange exchange, byte[] png) throws IOException {
        exchange.getResponseHeaders().add("Content-Type", "image/png");
        respond(exchange, 200, png);
    }

    private static byte[] pngBytes() {
        BufferedImage image = new BufferedImage(8, 8, BufferedImage.TYPE_INT_ARGB);
        image.setRGB(0, 0, 0xFFFF0000);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            ImageIO.write(image, "png", out);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out.toByteArray();
    }

    private static ImageFetcher.Sleeper recordingSleeper(List<Duration> sleeps) {
        return sleeps::add;
    }

    @Test
    void scalingProducesExactCanvasSize() {
        BufferedImage source = new BufferedImage(500, 300, BufferedImage.TYPE_INT_ARGB);
        int[] pixels = ImageFetcher.scaleToPixels(source, 256, 128);
        assertEquals(256 * 128, pixels.length);
    }

    @Test
    void scalingKeepsASolidColour() {
        BufferedImage source = new BufferedImage(64, 64, BufferedImage.TYPE_INT_ARGB);
        java.awt.Graphics2D g = source.createGraphics();
        g.setColor(new java.awt.Color(0x20, 0x80, 0xC0));
        g.fillRect(0, 0, 64, 64);
        g.dispose();

        int[] pixels = ImageFetcher.scaleToPixels(source, 128, 128);
        // Interior pixels must survive resampling unchanged; edges can pick up alpha from the canvas.
        int centre = pixels[64 * 128 + 64];
        assertEquals(0x20, (centre >> 16) & 0xFF);
        assertEquals(0x80, (centre >> 8) & 0xFF);
        assertEquals(0xC0, centre & 0xFF);
        assertEquals(0xFF, (centre >>> 24) & 0xFF);
    }

    @Test
    void rejectsNonHttpSchemes() {
        assertRejected("file:///etc/passwd", "only http and https");
        assertRejected("ftp://example.com/a.png", "only http and https");
        assertRejected("https:///no-host.png", "no host");
    }

    @Test
    void rejectsMalformedInput() {
        assertRejected("not a url at all", "does not look like a URL");
    }

    @Test
    void rejectsPrivateAndLoopbackHosts() {
        assertRejected("http://127.0.0.1/a.png", "private addresses");
        assertRejected("http://192.168.1.1/a.png", "private addresses");
        assertRejected("http://10.0.0.5/a.png", "private addresses");
        assertRejected("http://169.254.169.254/latest/meta-data", "private addresses");
        assertRejected("http://100.64.0.1/a.png", "private addresses");
        assertRejected("http://[fc00::1]/a.png", "private addresses");
        assertRejected("http://[fd12:3456::1]/a.png", "private addresses");
    }

    @Test
    void sendsRfcCompliantUserAgentAndImagePreferringAccept() throws Exception {
        byte[] png = pngBytes();
        AtomicReference<String> userAgent = new AtomicReference<>();
        AtomicReference<String> accept = new AtomicReference<>();
        handle("/headers", exchange -> {
            userAgent.set(exchange.getRequestHeaders().getFirst("User-Agent"));
            accept.set(exchange.getRequestHeaders().getFirst("Accept"));
            respondPng(exchange, png);
        });

        int[] pixels = ImageFetcher.fetchScaled(url("/headers"), 1, 1, true,
                client, FIXED_CLOCK, recordingSleeper(new ArrayList<>()));

        assertEquals(128 * 128, pixels.length);
        assertTrue(userAgent.get() != null && userAgent.get().contains("MapArtMaker/1.0.1"),
                "User-Agent missing version: " + userAgent.get());
        assertTrue(userAgent.get().contains("https://www.curseforge.com/minecraft/mc-mods/map-art-maker"),
                "User-Agent missing CurseForge URL: " + userAgent.get());
        assertTrue(accept.get() != null && accept.get().contains("image/png"),
                "Accept missing image/png: " + accept.get());
        assertFalse(accept.get().contains("image/webp"), "Accept must not advertise WebP: " + accept.get());
    }

    @Test
    void retriesAfter429UsingRetryAfterSeconds() throws Exception {
        byte[] png = pngBytes();
        AtomicInteger attempts = new AtomicInteger();
        handle("/retry-seconds", exchange -> {
            if (attempts.incrementAndGet() == 1) {
                exchange.getResponseHeaders().add("Retry-After", "1");
                respond(exchange, 429, null);
            } else {
                respondPng(exchange, png);
            }
        });
        List<Duration> sleeps = Collections.synchronizedList(new ArrayList<>());

        int[] pixels = ImageFetcher.fetchScaled(url("/retry-seconds"), 1, 1, true,
                client, FIXED_CLOCK, recordingSleeper(sleeps));

        assertEquals(128 * 128, pixels.length);
        assertEquals(2, attempts.get());
        assertEquals(List.of(Duration.ofSeconds(1)), sleeps);
    }

    @Test
    void retriesAfter429UsingRetryAfterHttpDate() throws Exception {
        byte[] png = pngBytes();
        AtomicInteger attempts = new AtomicInteger();
        String retryAt = ZonedDateTime.ofInstant(FIXED_CLOCK.instant(), ZoneOffset.UTC)
                .plusSeconds(4)
                .format(DateTimeFormatter.RFC_1123_DATE_TIME);
        handle("/retry-date", exchange -> {
            if (attempts.incrementAndGet() == 1) {
                exchange.getResponseHeaders().add("Retry-After", retryAt);
                respond(exchange, 429, null);
            } else {
                respondPng(exchange, png);
            }
        });
        List<Duration> sleeps = Collections.synchronizedList(new ArrayList<>());

        int[] pixels = ImageFetcher.fetchScaled(url("/retry-date"), 1, 1, true,
                client, FIXED_CLOCK, recordingSleeper(sleeps));

        assertEquals(128 * 128, pixels.length);
        assertEquals(2, attempts.get());
        assertEquals(List.of(Duration.ofSeconds(4)), sleeps);
    }

    @Test
    void doesNotRetryWhenRetryAfterExceedsMaximumDelay() {
        AtomicInteger attempts = new AtomicInteger();
        handle("/retry-too-long", exchange -> {
            attempts.incrementAndGet();
            exchange.getResponseHeaders().add("Retry-After", "60");
            respond(exchange, 429, null);
        });
        List<Duration> sleeps = Collections.synchronizedList(new ArrayList<>());

        ImageFetcher.FetchException error = assertThrows(ImageFetcher.FetchException.class,
                () -> ImageFetcher.fetchScaled(url("/retry-too-long"), 1, 1, true,
                        client, FIXED_CLOCK, recordingSleeper(sleeps)));

        assertEquals(1, attempts.get());
        assertTrue(sleeps.isEmpty(), "must not sleep when Retry-After is over the cap: " + sleeps);
        assertTrue(error.isRateLimited());
        assertEquals(429, error.statusCode());
        assertTrue(error.getMessage().contains("rate-limiting requests (429)"), error.getMessage());
    }

    @Test
    void retriesRepeated429WithExponentialBackoffThenFails() {
        AtomicInteger attempts = new AtomicInteger();
        handle("/always-429", exchange -> {
            attempts.incrementAndGet();
            respond(exchange, 429, null);
        });
        List<Duration> sleeps = Collections.synchronizedList(new ArrayList<>());

        ImageFetcher.FetchException error = assertThrows(ImageFetcher.FetchException.class,
                () -> ImageFetcher.fetchScaled(url("/always-429"), 1, 1, true,
                        client, FIXED_CLOCK, recordingSleeper(sleeps)));

        assertEquals(3, attempts.get());
        assertEquals(List.of(Duration.ofSeconds(1), Duration.ofSeconds(2)), sleeps);
        assertTrue(error.isRateLimited());
        assertEquals(429, error.statusCode());
    }

    @Test
    void retriesAfter503ThenSucceeds() throws Exception {
        byte[] png = pngBytes();
        AtomicInteger attempts = new AtomicInteger();
        handle("/retry-503", exchange -> {
            if (attempts.incrementAndGet() == 1) {
                respond(exchange, 503, null);
            } else {
                respondPng(exchange, png);
            }
        });
        List<Duration> sleeps = Collections.synchronizedList(new ArrayList<>());

        int[] pixels = ImageFetcher.fetchScaled(url("/retry-503"), 1, 1, true,
                client, FIXED_CLOCK, recordingSleeper(sleeps));

        assertEquals(128 * 128, pixels.length);
        assertEquals(2, attempts.get());
        assertEquals(List.of(Duration.ofSeconds(1)), sleeps);
    }

    @Test
    void doesNotRetry404() {
        AtomicInteger attempts = new AtomicInteger();
        handle("/missing", exchange -> {
            attempts.incrementAndGet();
            respond(exchange, 404, null);
        });
        List<Duration> sleeps = Collections.synchronizedList(new ArrayList<>());

        ImageFetcher.FetchException error = assertThrows(ImageFetcher.FetchException.class,
                () -> ImageFetcher.fetchScaled(url("/missing"), 1, 1, true,
                        client, FIXED_CLOCK, recordingSleeper(sleeps)));

        assertEquals(1, attempts.get());
        assertTrue(sleeps.isEmpty());
        assertFalse(error.isRateLimited());
        assertEquals(404, error.statusCode());
        assertTrue(error.getMessage().contains("the server answered 404"), error.getMessage());
    }

    @Test
    void rejectsRedirectToPrivateAddress() {
        handle("/redirect", exchange -> {
            exchange.getResponseHeaders().add("Location", url("/private-target"));
            respond(exchange, 302, null);
        });
        List<Duration> sleeps = Collections.synchronizedList(new ArrayList<>());

        ImageFetcher.FetchException error = assertThrows(ImageFetcher.FetchException.class,
                () -> ImageFetcher.download(URI.create(url("/redirect")), false, client,
                        FIXED_CLOCK, recordingSleeper(sleeps)));

        assertTrue(error.getMessage().contains("private addresses are blocked"), error.getMessage());
        assertEquals(-1, error.statusCode());
    }

    @Test
    void followsRelativeRedirectAndStopsAfterRedirectLimit() throws Exception {
        byte[] png = pngBytes();
        handle("/rel-start", exchange -> {
            exchange.getResponseHeaders().add("Location", "/rel-final");
            respond(exchange, 302, null);
        });
        handle("/rel-final", exchange -> respondPng(exchange, png));
        handle("/loop", exchange -> {
            exchange.getResponseHeaders().add("Location", "/loop");
            respond(exchange, 302, null);
        });

        int[] pixels = ImageFetcher.fetchScaled(url("/rel-start"), 1, 1, true,
                client, FIXED_CLOCK, recordingSleeper(new ArrayList<>()));
        assertEquals(128 * 128, pixels.length);

        ImageFetcher.FetchException loopErr = assertThrows(ImageFetcher.FetchException.class,
                () -> ImageFetcher.fetchScaled(url("/loop"), 1, 1, true,
                        client, FIXED_CLOCK, recordingSleeper(new ArrayList<>())));
        assertTrue(loopErr.getMessage().contains("too many redirects"), loopErr.getMessage());
    }

    @Test
    void doesNotRetry503WhenRetryAfterExceedsMaximumDelay() {
        AtomicInteger attempts = new AtomicInteger();
        handle("/503-long", exchange -> {
            attempts.incrementAndGet();
            exchange.getResponseHeaders().add("Retry-After", "999999999999999999999999");
            respond(exchange, 503, null);
        });
        List<Duration> sleeps = Collections.synchronizedList(new ArrayList<>());

        ImageFetcher.FetchException error = assertThrows(ImageFetcher.FetchException.class,
                () -> ImageFetcher.fetchScaled(url("/503-long"), 1, 1, true,
                        client, FIXED_CLOCK, recordingSleeper(sleeps)));

        assertEquals(1, attempts.get());
        assertTrue(sleeps.isEmpty());
        assertFalse(error.isRateLimited());
        assertEquals(503, error.statusCode());
    }

    @Test
    void parsesRetryAfterValues() {
        String futureDate = ZonedDateTime.ofInstant(FIXED_CLOCK.instant(), ZoneOffset.UTC)
                .plusSeconds(3)
                .format(DateTimeFormatter.RFC_1123_DATE_TIME);
        String pastDate = ZonedDateTime.ofInstant(FIXED_CLOCK.instant(), ZoneOffset.UTC)
                .minusSeconds(10)
                .format(DateTimeFormatter.RFC_1123_DATE_TIME);

        assertEquals(Optional.empty(), ImageFetcher.parseRetryAfter(null, FIXED_CLOCK));
        assertEquals(Optional.empty(), ImageFetcher.parseRetryAfter("  ", FIXED_CLOCK));
        assertEquals(Optional.empty(), ImageFetcher.parseRetryAfter("not-a-date", FIXED_CLOCK));
        assertEquals(Optional.empty(), ImageFetcher.parseRetryAfter("-5", FIXED_CLOCK));
        assertEquals(Optional.empty(), ImageFetcher.parseRetryAfter("+5", FIXED_CLOCK));
        assertEquals(Optional.of(Duration.ofSeconds(2)), ImageFetcher.parseRetryAfter("2", FIXED_CLOCK));
        assertEquals(Optional.of(Duration.ZERO), ImageFetcher.parseRetryAfter("0", FIXED_CLOCK));
        assertTrue(ImageFetcher.parseRetryAfter("999999999999999999999999", FIXED_CLOCK)
                .map(d -> d.compareTo(ImageFetcher.MAX_RETRY_DELAY) > 0)
                .orElse(false));
        assertEquals(Optional.of(Duration.ofSeconds(3)), ImageFetcher.parseRetryAfter(futureDate, FIXED_CLOCK));
        assertEquals(Optional.of(Duration.ZERO), ImageFetcher.parseRetryAfter(pastDate, FIXED_CLOCK));
    }

    private static void assertRejected(String url, String expectedFragment) {
        ImageFetcher.FetchException e = assertThrows(ImageFetcher.FetchException.class,
                () -> ImageFetcher.fetchScaled(url, 1, 1, false));
        assertTrue(e.getMessage().contains(expectedFragment),
                "expected message about '" + expectedFragment + "' but got: " + e.getMessage());
    }
}
