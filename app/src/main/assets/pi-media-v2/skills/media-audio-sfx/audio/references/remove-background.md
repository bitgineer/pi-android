# Foreground Cutout & Text-Behind-Subject Compositing (Pi Android)

Pi Android does **not** ship a desktop ONNX background-matting CLI (`remove-background`). Whenever the user supplies a transparent foreground asset (a `.png` cutout for a freeze-frame or a transparent `.webm` video cutout), use the compositing patterns below in HyperFrames HTML.

## Text-Behind-Subject Pattern (Two Essential Rules)

```html
<video
  src="presenter.mp4"
  id="bg"
  data-start="0"
  data-duration="6"
  data-track-index="0"
  muted
  playsinline
></video>

<h1 id="headline" style="position:absolute; inset:0; z-index:2; ...">HEADLINE</h1>

<div class="cutout-wrap" style="position:absolute; inset:0; z-index:3; opacity:0" data-layout-allow-occlusion>
  <video
    src="presenter-cutout.webm"
    data-start="0"
    data-duration="6"
    data-track-index="1"
    muted
    playsinline
  ></video>
</div>
```

```js
// Flip the wrapper's opacity at the reveal, NOT the timed <video> element's
tl.set(".cutout-wrap", { opacity: 1 }, 3.3);
```

1. **Animate the wrapper, not the timed `<video>`:** Active timed clips stay opaque, so put opacity/scale transitions on a non-timed wrapper `<div>`.
2. **Start both base and cutout from `data-start="0"`** (with matching `data-in` / `data-media-start`) so hardware video frames stay locked in sync with zero 1-frame pop at the cut.
3. **Share camera transforms:** If you punch in or shake the camera, wrap both the base video and the cutout inside one shared camera container so edges never drift apart.
4. **Verify visually:** Run `pimedia still <projectDir> --at 3.5s -o check-cutout.png` to verify headline readability (aim for 30–55% occlusion behind a speaker's head — never >65%).
