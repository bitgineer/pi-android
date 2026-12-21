---
name: hyperframes
description: Author and render deterministic HTML/CSS/SVG/GSAP/Lottie/Canvas/WebGL videos on Pi Android's 3-Tier Media3 Hardware + HyperFrames Studio (`studio` tool and `pimedia` CLI). Includes official HyperFrames craft docs, runtimes guide, 13 frame presets, 3 CSS themes, 13 GLSL shader transitions, and 461 bundled offline registry components/blocks/examples.
---

# HyperFrames on Pi Android Studio

HyperFrames turns a single deterministic `index.html` composition into a frame-accurate hardware-encoded video. On Pi Android, **there is no desktop Framey app, no cloud login, and no telemetry** — Media3 handles hardware `<video>` decode, multi-track `<audio>` mixing, and `MediaCodec` encoding while HyperFrames owns all visual layout, typography, captions, transitions, color styling, and motion through a zero-copy system WebView OES overlay.

## Authoring Contract (Deterministic & Seek-Driven)

1. **Root composition attributes** on `<div data-composition-id="root" data-width="1080" data-height="1920" data-fps="30" data-duration="10s">`:
   - Set explicit `data-width`, `data-height`, `data-fps`, and `data-duration` (seconds like `8s` or ms like `8000ms`), plus optional `data-bg="#0A0A0C"`.
   - Build all color looks, vignettes, grain, captions, transitions, and Lottie motion directly in HTML/CSS/SVG/WebGL (e.g. CSS `filter`, `mix-blend-mode`, `backdrop-filter`, SVG filters, GSAP, `window.__hfLottie`, or `<script src="/pi-runtime/shader-transitions.js"></script>` for upstream's 13 WebGL transitions via `window.HyperFramesShaderTransitions`).
2. **Real media layers (`<video>` and `<audio>`)**:
   - Place `<video src="..." data-start="0s" data-in="1s" data-out="5s" data-playback-rate="1.0" data-volume="1.0">` (also supports `data-media-start`) and `<audio src="..." data-start="0s" data-duration="10s" data-volume="0.5" data-fade-in="400ms" data-fade-out="600ms" data-auto-duck="true" loop>`. Keep `data-volume` between `0` and `3.98` (`1.0 = 0 dB`, `3.98 = +12 dB`).
   - Both `<video>` and `<audio>` tracks are always extracted into the native Media3 hardware audio/video pipeline — audio is NEVER dropped when HTML graphics are overlaid.
   - **Transparent HTML overlays over `<video>`**: In Tier 2 (`tier2_hyperframes_oes`), `<video>` is hardware-decoded full-frame by Media3 (`LAYOUT_SCALE_TO_FIT`) and the HTML overlay layer composites on top with guaranteed per-pixel ARGB alpha. Set `background: transparent` on `html`, `body`, and `[data-composition-id]` (the engine also auto-transparentizes `<video>` ancestor containers and strips duplicate `<video>`/`<audio>` `src` attributes in the overlay WebView to save decoder memory). Put captions, scrims, color overlays, cards, and motion on independent HTML overlay elements rather than applying CSS `transform`/`filter`/`clip-path` directly onto `<video>`.
   - Local relative files, `/sdcard/...`, workspace paths, and `content://` MediaStore URIs all work. Prefer local/offline scripts over `https://` CDN links so mobile renders never stall on flaky networks.
3. **Deterministic animation protocols (no `requestAnimationFrame` clock loops!)**:
   Pi Studio waits for `document.fonts.ready`, `<img>` decoding, and `window.__hf.buildReady` before frame 0, then seeks every frame deterministically via all official HyperFrames hooks:
   - **GSAP**: `window.gsap.globalTimeline` and `window.__timelines` map are paused and seeked to exact seconds.
   - **CSS `@keyframes` / Web Animations API**: `document.getAnimations()` are paused and seeked to exact milliseconds.
   - **Custom Canvas / Three.js / WebGL / Generative**: Listen to `window.addEventListener("hf-seek", (e) => renderAt(e.detail.time))` (`e.detail.time` in seconds, `e.detail.ms` in ms, plus `e.detail.waitUntil(promise)` for async frames). Also supports `window.__hf.seek(ms)` / `window.__piSeek(ms)`.
   - **Lottie / dotLottie**: Push paused instances to `window.__hfLottie = [...]`.
   - **anime.js v4**: Push paused instances to `window.__hfAnime = [...]`.
   - **Runtime helpers**: `window.__hyperframes.getVariables()` reads injected `--vars` / `vars` values, and `window.__hyperframes.fitTextFontSize(text, { fontFamily, fontWeight, maxWidth, baseFontSize, minFontSize })` auto-fits headline/caption text to prevent clipping.
   - **Static HTML overlays**: Pages with NO scripts/animations (or `data-static="true"`) paint once into the OES surface and skip per-frame WebView redraws automatically.
4. **Reuse before hand-building**:
   - Scaffold a new project offline: `pimedia init ./my-video --width 1080 --height 1920 --duration 8s --theme bold`
   - Read bundled craft docs anytime: `pimedia docs list` / `pimedia docs motion`
   - Search the **461 bundled offline** components, blocks, and examples first:
     `pimedia catalog --query "<effect in English>" --json`
   - Install offline in ~25 ms:
     `pimedia add <name> [destDir] --json`
   - Use bundled CSS themes (`pimedia themes` -> `bold.css`, `editorial.css`, `neutral.css`), the 13 bundled `assets/frame-presets/` skins & fonts, and `pimedia shaders` for the 13 bundled WebGL shader transitions.

## Build, Verify & Render Workflow

1. **Inspect & Check**: `pimedia info <projectDir>` summarizes clips/timings; `studio` with `action: "check"` (or `pimedia check <projectDir>`) validates HTML, assets, duration, render tier (`tier0_passthrough` / `tier1_media3_hardware` / `tier2_hyperframes_oes`), and runs upstream Blink audits (layout/overlap, WCAG contrast, blank-span, and frozen-motion).
2. **Visual still verification**: `studio` with `action: "still"` at key `timeMs` timestamps, or batch multiple timestamps via `pimedia still <projectDir> --at 0.5s,1.5s,3.0s -o stills/` — inspect the rendered PNGs before encoding the full video.
3. **Fast preview**: `studio` with `action: "preview"` (or `pimedia preview <projectDir>`) for a fast 720p hardware MP4 preview.
4. **Final hardware render**: `studio` with `action: "render"` (or `pimedia render <projectDir> -o out.mp4`) — supports `quality: "fast"|"balanced"|"high"`, `targetSizeMb` (`--target-size-mb`), `vars` (`--vars`), `verifyFrames: [500, 3000, 7000]`, and `saveToGallery: true`.
5. **PDF decks / posters**: `studio` with `action: "pdf"` (or `pimedia pdf <htmlPath> -o deck.pdf`).

## Official Craft References (Bundled Locally)

| Topic | Reference File |
| --- | --- |
| Format, scenes, attributes, media | `references/format.md` |
| Runtimes: GSAP, CSS, WAAPI, Lottie, anime.js, Three.js, `hf-seek` | `references/runtimes.md` |
| Motion: eases, titles, cuts, punch-ins, speed ramps | `references/motion.md` |
| Look, palette, typography, reference matching | `references/look.md` |
| Real places/maps, websites, kinetic type | `references/film.md` |
| Captions & overlays over talking heads | `references/captions.md`, `references/overlays.md` |
| Sound design & pacing | `references/sound.md` |
| Story, spec, storyboard & review checklists | `references/story.md`, `references/spec.md`, `references/storyboard.md`, `references/review.md` |
| Path tracing & WebGL/3D heavy shaders | `references/path-tracing.md` |
| Video types (launch, explainer, data, music, vertical, 3D, character) | `references/types/*.md` |
| Official CSS themes & theme contract | `themes/CONTRACT.md`, `themes/{bold,editorial,neutral}.css` |
| 13 bundled frame presets & caption skins | `assets/frame-presets/*` |
