# Changelog

## v1.0.1

- Image requests now identify the mod with a standard User-Agent and prefer image formats the converter can read, so image hosts stop converting or rejecting downloads unexpectedly.
- Rate-limited (HTTP 429) and temporarily unavailable (HTTP 503) responses are retried briefly, respecting `Retry-After`; long waits fail fast instead of blocking a download slot.
- Rate-limiting now shows a localized message. In multiplayer, when the server is rate-limited, the client fetches the URL directly from the player's machine and uploads the artwork through the normal tile path.
- Redirects are validated on every hop, including blocking private, ULA, and CGNAT addresses as well as HTTPS-to-HTTP downgrades.
- Relaxed the NeoForge 1.21.1 loader dependency range to `[21.1,)` so older 21.1.x installations are not rejected, and aligned the Fabric metadata support link.

## v1.0.0

- Initial release: craft map art from an image URL or a dropped image file and hang the maps in item frames.
