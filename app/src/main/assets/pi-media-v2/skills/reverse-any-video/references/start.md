# Opening & Delivering a Reverse Project (Pi Android)

Reversing a reference video on Pi Android runs **100% locally on-device** using `media_library` and `studio` — no cloud account, no credits, no desktop Framey server required.

## 1. Set Up the Project Cleanly

1. **Probe the reference video** first:
   ```bash
   pimedia media probe <video>
   ```
   Record exact `width`, `height`, `fps`, `durationMs`, and audio stream info.
2. **Scaffold the HyperFrames project** matching the reference canvas:
   ```bash
   pimedia init ./rebuilt-video --width <w> --height <h> --fps <fps> --duration <dur>s
   ```
3. **Extract structural measurements**:
   - Shot cuts & contact sheet: `pimedia media scene-cuts <video>`
   - Balanced timeline strip: `pimedia media strip <video> --buckets 12`
   - Audio loudness, speech intervals, BPM & beats: `pimedia media analyze-audio <video>`
   - Exact transition/caption frames: `pimedia media frames <video> --timestamps-ms 500,1200,2400 --exact`

## 2. Verify Side-by-Side as You Build

- Run `pimedia check ./rebuilt-video` after every major structural edit to catch missing assets, broken tags, or deprecated fields early.
- Capture key timestamps with multi-timestamp stills:
  ```bash
  pimedia still ./rebuilt-video --at 0.5s,2.0s,4.5s -o ./verify-stills
  ```
- Compare your rendered stills directly against the reference frames extracted with `media_library` `frames` at the exact same `timeMs` values until typography, ink weight, placement, colors, and pacing match.

## 3. Render & Hand Over

- Render a fast 720p check first (`pimedia preview ./rebuilt-video`), then render the final master (`pimedia render ./rebuilt-video -o final.mp4 --quality high`).
- Optionally save the finished video to the user's Android Gallery via `studio` `render` with `saveToGallery: true` (or `pimedia media save final.mp4`).
- In your reply to the user, keep it short and clear: share the finished render path (and Gallery album if saved), note any substituted fonts or source clips kept as footage, and avoid internal jargon.
