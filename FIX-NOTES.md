# Playback fix — InnerTube with an ungated client

## What was broken
The player request went out as a client YouTube now gates, so `music.youtube.com/youtubei/v1/player`
answered `400 Precondition check failed`. The Piped fallback (`pipedapi.kavin.rocks`) is a dead
instance returning `403` HTML, which surfaced as `NoTransformationFoundException` and hid the real
error.

## What changed
1. **`VisionOsStreamsEndpoint.kt` (new)** — resolves streams directly over InnerTube using client
   identities that are not PO-token gated, tried in order:
   - `VISIONOS` (client 101, version 1.04, device RealityDevice17,1) — as NewPipe v0.27.2 ships
   - `ANDROID_VR` (client 28, version 1.65.10, Quest 3) — second in Metrolist's client catalog
   It parses `streamingData.adaptiveFormats` for audio and `formats` for muxed video, and reports
   `playabilityStatus` when a client is refused so the next one is tried.
2. **`YouTubeStreamResolver.kt`** — the new tier runs *first*. NewPipe, ytmkt and the YouTube Music
   API path remain untouched as fallbacks, so nothing that worked before was removed.
3. **`gradle/libs.versions.toml`** — `newpipe = "v0.26.5"` → `"v0.27.2"`. 0.27.0 removed the
   Android/iOS PO-token helpers precisely because those clients stopped working; this extension
   does not call any of the removed APIs, so the bump is safe.

## Not changed on purpose
- The vendored `ytm-kt-local` submodule (gitlab.com/syk.sh/ytm-kt) is untouched. Its Piped call is
  now a lower-priority fallback and can no longer mask the InnerTube result.
- No other playback, search, library or UI code was modified.

## Build
Requires the Android SDK and the two submodules (`git submodule update --init --recursive`).
CI builds an `.eapk` via `./gradlew assembleDebug`; the shadow jar task also exists.
