# Audio Workflow on Pi Android (BGM, Voiceover, SFX, Analysis)

On Pi Android, all audio decoding, resampling, multi-track mixing, edge fades, and speech auto-ducking run natively inside the **Media3 hardware audio pipeline** (used by both HyperFrames HTML `<audio>` / `<video>` tags and Media3 Timeline JSON `audioTracks`).

## 1. Sources You Can Use Locally

- **User's voiceover or music files**: workspace files, `/sdcard/...`, or Android Gallery audio (`media_library` `list` with `kind: "audio"`).
- **19 bundled offline SFX**: inspect with `pimedia sfx list` and resolve exact paths with `pimedia sfx path <name>` (see `audio/references/sfx.md`).
- **Original video sound**: keep `<video data-has-audio="true">` or extract/reference it cleanly as `<audio src="<video>" data-start="0s">` while muting re-cut `<video muted>` segments.

## 2. Measure Loudness, Speech & Beats First

Always inspect audio before cutting or mixing:

```bash
pimedia media analyze-audio <audioOrVideoPath>
```

Returns:
- **Loudness**: ITU-R BS.1770-5 integrated LUFS, LRA, and 4x True-Peak (dBTP).
- **Speech / Silence intervals (`speechRanges`)**: music-aware VAD intervals you can pass directly into `duckWindows` on BGM tracks.
- **Rhythm (`bpm`, `beats`, `waveformPeaks`)**: Spectral-Flux beat timestamps for beat-synced scene cuts and HyperFrames motion hits.

## 3. Mixing & Auto-Ducking

- Set `data-volume` (or JSON `gain`) so dialogue sits clearly above music (typically BGM `0.15–0.30` under voice, `0.60–0.85` solo) and SFX sit around `0.35`.
- Add smooth edge fades via `data-fade-in` / `data-fade-out` (or `fadeInMs` / `fadeOutMs`) to prevent clicks.
- Enable automatic ducking under dialogue with `data-auto-duck="true"` (or explicit `duckWindows: [[startMs, endMs], ...]`).
- Verify the final rendered video's audio with `pimedia media analyze-audio <rendered.mp4>` to confirm sound is present, peaks stay under −1 dBTP, and loudness sits around −16 to −14 LUFS.
