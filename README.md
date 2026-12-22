# YouTube Music for Echo — playback fix

A fork of [Eco-Youtube_Music](https://github.com/abhishekkchoudharyy/Eco-Youtube_Music) that fixes
playback: tracks stream without the ten-second stall and without intermittent 403s.

Updates for this build come from **this** repository, not upstream, so installing an update cannot
replace a working build with an untested one.

## What was wrong

Two separate faults, both in how the stream URL was fetched:

1. **Throttled first request.** The CDN serves the request ExoPlayer produces at roughly 40 Kbps,
   while a ranged request is served at full speed — which is why seeking used to "fix" playback.
   The player cannot be told to send a different request: `DefaultHttpDataSource` sets its own
   `Range` and overwrites whatever an extension supplies.
2. **Intermittent 403s.** Some stream URLs were refused on first fetch and only worked on retry.

## What changed

- **Localhost stream proxy.** The extension serves each source on `127.0.0.1` and fetches the CDN
  itself with a ranged request, so the fast path is used from the first byte. The player never
  talks to `googlevideo.com` directly. Every resolution tier goes through it.
- **Client order.** Android VR first, then visionOS — the two clients that still resolve without a
  token. URLs from both are offered together so a refused one fails over instead of erroring.
- **visitorData** is sent with the player request, and the signed-in session (cookie and
  authorization) is attached when one exists.
- **NewPipeExtractor v0.27.2**, up from v0.26.5.
- **Failure passthrough.** The proxy forwards the CDN's real status, so a refused request reaches
  the player as a 403 it can fail over from instead of an unparseable body.
- **One retry, identity encoding, socket timeout** on the proxy, to keep transient failures away
  from playback.
- **arm64-v8a only**, so the APK stays small.

## Install

Download the newest `.eapk` from [Releases](../../releases), then in Echo: Extensions → install
from file. Uninstall the previous build first.

## Notes

- Audio is served as Opus, the highest-bitrate format YouTube offers for these tracks.
- The proxy adds no transcoding: it copies bytes between sockets. Cost is one thread and a 64 KB
  buffer per active stream.
- Not affiliated with YouTube or Echo. Built for personal use.

## Credits

- [Echo Music](https://github.com/Brahmkshatriya/Echo) and the original
  [Eco-Youtube_Music](https://github.com/abhishekkchoudharyy/Eco-Youtube_Music) extension.
- [NewPipeExtractor](https://github.com/TeamNewPipe/NewPipeExtractor) — extraction and signature work.
- [quackjs](https://github.com/MetrolistGroup/quackjs) — `n` transforms.
- [Metrolist](https://github.com/MetrolistGroup/Metrolist) — reference for client selection.
