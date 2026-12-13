# Narration → Captions (Pi Android)

When building a narrated video with synchronized captions on Pi Android:

1. **Prepare the narration file** (user recording from Gallery/workspace or an `.mp3`/`.wav` generated via an external TTS API in `assets/voice/`).
2. **Analyze speech boundaries on-device**:
   ```bash
   pimedia media analyze-audio assets/voice/narration.mp3
   ```
   Use the returned `durationMs` to set your scene lengths and `speechRanges` to align caption groups (or align word timestamps returned by your external TTS/ASR API).
3. **Wire caption components offline**:
   ```bash
   pimedia catalog --tag caption-style --json
   pimedia add caption-highlight ./compositions --json
   ```
4. **Fit & verify**: size caption groups with `window.__hyperframes.fitTextFontSize(...)`, add a hard `tl.set(el, { opacity: 0, visibility: "hidden" }, end)` exit on every group, and inspect key timestamps with `pimedia still <projectDir> --at 0.5s,2.5s,5.0s -o verify-captions/`.
