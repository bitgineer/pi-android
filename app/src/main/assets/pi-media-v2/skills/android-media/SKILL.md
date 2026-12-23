---
name: android-media
description: Pi Android native MediaStore gallery inspection, frame/strip/scene/audio analysis, EXIF/XMP editing, and 3-Tier Media3 Hardware + HyperFrames Studio (`media_library`, `studio`, and `pimedia` CLI).
---

# Pi Android Native Media & Studio

Pi Android cleanly separates low-level media engineering from visual design:
- **Media3 Hardware Pipeline** handles rock-solid, fast bottom-layer work: lossless stream-copy passthrough, `<video>` hardware decode, multi-track audio mixing/fades/ducking, system WebView zero-copy OES compositing, and `MediaCodec` hardware encoding.
- **HyperFrames (HTML/CSS/SVG/GSAP/Lottie/WebGL + 456 bundled offline components)** handles all typography, captions, lower thirds, transitions, color looks, charts, and motion graphics using standard Web capabilities instead of hand-rolled video-editor shaders.

You have two native tools plus the `pimedia` CLI (installed on `PATH` in both Ubuntu PRoot and Termux):

## 1. `media_library` — Zero-Dependency Gallery, Inspection & Analysis
All actions work on MediaStore `content://` URIs, `/sdcard/...`, `~/...`, and workspace-relative paths:
- `browse` — One-shot visual gallery browser: runs SQL filtering (defaults to visual `image`+`video` so `#01..#NN` tiles match `items[]` 1:1 with `tileIndex`) + 4-way parallel hardware thumbnail sheet (`type`, `album`, `query`, `favoriteOnly`, `minDurationMs`, `afterSec`, `beforeSec`, `volume`, `limit` 1..36 def 16). Prefer this with `inlineImage: true` over calling `strip` on multiple videos!
- `list` — Fast single-table SQL query over photos/videos/audio (`type`: `all|visual|image|video|audio`, `album`, `query`, `minDurationMs`, `maxDurationMs`, `minWidth`, `afterSec`, `beforeSec`, `favoriteOnly`, `sinceGeneration`, `volume`, `sortBy`, `limit` 1..1000 + `offset` pagination). Emits `displayWidth`/`displayHeight`, `orientation`, `bucketId`, `relativePath`, `isFavorite`, `captureFrameRate`, `bitrate`, `mediaVersion`, and `generation`.
- `stats` — Cached MediaStore gallery totals (image/video/audio/favorite/album counts, total size, durations, mounted volumes, and `mediaVersion`/`generation`).
- `albums` — Fast single-table gallery folders with item counts, `bucketId`, `relativePath`, and `volume` support (generation-cached on API 30+).
- `thumbnail` — Instant hardware-cached gallery thumbnails (`source` or batch `sources[]`, `maxWidth`, `inlineImage: true`) via Android `ContentResolver.loadThumbnail()`.
- `inspect` — Exact resolution, display dimensions, fps, `captureFrameRate`, codec, bitrate, duration, rotation, HDR `ColorInfo`, video/photo GPS (when `ACCESS_MEDIA_LOCATION` is held), audio ID3 tags, and EXIF/XMP metadata (single `source` or 4-way parallel batch `sources[]`, fingerprint-cached).
- `analyze` — Full video dossier (`include`: `["inspect","strip","scene_cuts","audio"]`, `inlineImage: true`). Uses a **single hardware GPU pass** with early-stop for videos `<= 2 min`, automatically switching to fast keyframe sampling for longer videos (`> 2 min`) while running BS.1770-5 audio analysis in parallel.
- `frames` — Extract keyframe or exact still PNG/JPEG/WebP frames from videos **or** static images (`timestampsMs`, `intervalMs`, `exact`, `maxWidth`, or batch `sources[]`/`items[]`).
- `strip` — Generate a balanced timestamped timeline contact strip (`buckets`, `columns`, `beatAligned`, `exact` def `false`, `outputDir`). Avoid issuing parallel `strip` calls across multiple clips — use `browse` or `contact_sheet(sources=[...])` instead.
- `contact_sheet` — Build a multi-source visual overview sheet (`sources`, `framesPerSource`, `columns`, 4-way parallel hardware thumbnails) or single-video grid.
- `scene_cuts` — Hardware `FrameDropEffect` + HSV Bhattacharyya shot boundary detection with optional zero-second-pass midpoint contact sheet (`contactSheet: true`).
- `scan` — Hardware GPU brightness/motion/sharpness anomaly scan over a video (optional `region: { x, y, w, h }` in normalized `[0..1]` or pixel coordinates; `stepMs: 0` scans every frame).
- `analyze_audio` — ITU-R BS.1770-5 LUFS loudness, 4x True-Peak, speech-over-music-aware VAD (`speechRanges`, `hasSpeechOverMusic`), waveform peaks, bounded `timeline` curve (`maxTimelinePoints`), and Spectral-Flux BPM/beats (single `source` or 2-way parallel batch `sources[]`, fingerprint-cached).
- `exif` — Read, update (with full UTF-8/CJK/Emoji XMP support on JPEG/PNG/WebP), or strip metadata (`stripAll: true`, `inPlace: true`).
- `import` / `save` — Copy gallery items into workspace or export finished renders back into Android Gallery (`album`, `overwrite: true` by default replaces an existing app-owned entry cleanly instead of creating `name (1).mp4` duplicates).

## 2. `studio` — 3-Tier Media3 Hardware + HyperFrames Studio
Unified engine for **both** declarative Media3 hardware timelines **and** HyperFrames HTML/CSS/SVG/WebGL projects:
- `check` — Lint & plan a project: validates assets, Media3 `effects`/`audioEffects`/`speedSegments`, 4-check passthrough probe, `data-volume` / opaque root backgrounds / external scripts, and reports chosen render tier (`tier0_passthrough` / `tier1_media3_hardware` / `tier2_hyperframes_oes`) and cache status.
- `still` — Capture crisp PNG/JPEG/WebP frame(s) at `timeMs` or batch `timesMs` (`imageQuality` 10..100, `enableUltraHdr: true` on Android 14+ for Gainmap JPEG, `inlineImage: true`) without full encode.
- `preview` — Render a fast 720p hardware MP4 preview.
- `render` — Full hardware-accelerated MP4/WebM/fMP4/M4A/WAV export with `verifyFrames` (count 1..6) or `verifyTimesMs` (explicit ms), `hdrMode` (`auto|keep|tone_map|tone_map_mediacodec`), `iFrameIntervalSec`, `maxBFrames`, `portraitEncoding`, `retainUltraHdr` (Android 14+ Ultra HDR image -> HDR video), `resumeFromPath` (`Transformer.resume()`), and `saveToGallery: true` (`overwrite: true` by default).
  - **Tier 0 (`tier0_passthrough`)**: Lossless stream copy when codecs, resolution, rotation, and HDR match and no effects/HTML graphics/custom encoder flags are needed.
  - **Tier 1 (`tier1_media3_hardware`)**: Native Media3 1.11.1 hardware decode, trim, concat, PiP/split-screen (`rect`/`zIndex`), variable speed curves (`speedSegments` via `SpeedProvider`), multi-track audio mixing/fades/ducking, and **1:1 official Media3 GPU & Audio effects** with zero WebView overhead:
    - **15 GPU Video Effects** (`effects` on clip or global; all support optional `startMs`/`endMs` via `TimestampWrapper`): `crop`, `scale_rotate`, `lanczos`, `brightness`, `contrast`, `hsl`, `rgb`, `filter` (`grayscale`/`inverted`), `lut` (`.cube` or `N×N²` PNG via `SingleColorLut`), `blur`, `blur_bg` (`GaussianBlurWithFrameOverlaid` blurred vertical background), `alpha`, `fps` (`FrameDropEffect`, auto-selects exact simple divisor mode), `text` (static `TextOverlay` or dynamic `{time}`/`{timecode}`/`{seconds}` `CanvasOverlay`), `image` (`BitmapOverlay`). HDR inputs automatically tone-map via OpenGL when SDR-only effects are used.
    - **5 Audio Processors** (`audioEffects` on clip, track, or global): `skip_silence` (`SilenceSkippingAudioProcessor`), `pitch` (`SonicAudioProcessor` pitch/resample), `channel_mix` (`mono`/`stereo`/`pan`/`matrix`, 1..8 channels), `channel_map` (`ChannelMappingAudioProcessor`), `gain_curve` (`GainProcessor` + `DefaultGainProvider` fades, `gain` 0..1.0).
  - **Tier 2 (`tier2_hyperframes_oes`)**: Deterministic true-alpha WebView overlay on top of Media3 hardware `<video>` + `<audio>` (composable with Tier 1 effects!), supporting GSAP, CSS animations, WAAPI, `hf-seek`, `window.__hfLottie`, `window.__hfAnime`, Three.js, Canvas & WebGL (auto-transparentizes `<video>` ancestor containers; static HTML overlays paint once and reuse the GPU texture).
- `pdf` — Export an HTML page or multi-slide deck cleanly to PDF.
- `cache_clear` — Clear the 180 MB content-addressed segment cache and probe cache.

## 3. `pimedia` CLI (Ubuntu & Termux)
Run directly from bash for scripting, project scaffolding, offline HyperFrames registry lookup, and asset installation:
- `pimedia init [dir] [--width 1080 --height 1920 --fps 30 --duration 5s --theme bold --title "..."]` — Scaffolds a ready-to-render HyperFrames composition offline.
- `pimedia docs [list | <topic>]` — Prints bundled offline HyperFrames craft & audio reference guides (e.g. `format`, `runtimes`, `motion`, `captions`, `sound`, `review`, `sfx`).
- `pimedia info|timeline <projectDir|index.html>` — Summarizes root dimensions, fps, duration, and every timed clip (`absStart`/`absEnd`).
- `pimedia catalog --query "<intent>" [--tag <tag>] [--type component|block|example] --json`
- `pimedia add <name> [destDir] --json` — Installs any of the **456 bundled offline** components/blocks/examples in ~25 ms (no internet required).
- `pimedia themes` / `pimedia theme <bold|editorial|neutral> [destDir]`
- `pimedia sfx list` / `pimedia sfx path <name>` — Bundled offline MP3 sound effects.
- `pimedia check|still|preview|render|pdf <projectDir|index.html|timeline.json>` (supports multi-timestamp `pimedia still --at 0.5s,1.5s,3.0s -o stillsDir`, `--target-size-mb <N>`, and `--vars '{...}'`; `render`/`preview`/`still` surface any deprecation `warnings` & `issues` directly in the response).
- `pimedia media browse|list|stats|albums|thumbnail|probe|analyze|frames|strip|contact-sheet|scene-cuts|scan|analyze-audio|exif|import|save`

## Related Skills
- `/hyperframes` — Authoring deterministic HTML/CSS/SVG/GSAP/Lottie/Canvas/WebGL videos, craft & review guides, frame presets, themes, runtimes.
- `/hyperframes-registry` — Searching & wiring the 456 bundled offline HyperFrames blocks, components, and examples.
- `/media-audio-sfx` — Bundled offline SFX, BGM/mixing/ducking, loudness/BPM analysis, and CSS/SVG visual look recipes.
- `/reverse-any-video` — Frame-by-frame analysis and recreation of reference videos using `media_library` + `studio`.
