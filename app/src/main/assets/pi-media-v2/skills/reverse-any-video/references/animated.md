# Animated & Illustrated Films (On-Device)

In a hand-painted or 3D-animated film, character acting and the painted world are baked into the footage. Decide shot by shot what belongs in editable HyperFrames code vs trimmed source clips.

## What to Rebuild in Code vs Keep as Clips

- **Rebuild in editable HTML/CSS/SVG/GSAP/Canvas/WebGL:** typography, titles, handwriting reveals, logos, end cards, UI cards, charts, light overlays (flashes, glows, gradients), and parallax camera moves over still illustrations.
- **Keep as trimmed `<video>` / `<img>` clips:** frame-by-frame character acting, organic fluid/smoke morphs, or dense hand-painted brushwork that code cannot faithfully draw.
- **Hybrid shots:** keep the trimmed footage clip on the base layer (`data-in`, `data-out`, `data-playback-rate`) and layer editable HyperFrames titles, flashes, color looks (CSS `filter` / `mix-blend-mode`), and transitions on top.

## Shot Workflow on Pi Android

1. **Verify cuts visually.** Sudden flashes or lighting changes can trigger false shot cuts in `media_library` `scene_cuts`. Extract exact frames on either side with `media_library` `frames` (`exact: true`) and treat the same scene under changing light as one continuous shot.
2. **Trim cleanly at dissolve boundaries.** Set `data-in` and `data-out` to exclude blended frames from neighboring shots, then recreate dissolves/wipes cleanly in CSS/GSAP.
3. **Align framing and speed.** Compare key frames against `studio` `still` captures (`pimedia still --at t1,t2 -o verify/`) and tune `data-in` (`data-media-start`) and `data-playback-rate` per shot until motion hits land on the exact reference beat.
4. **Document the split.** Note in your summary (or `REVERSE.md`) which layers are editable HTML/CSS/GSAP and which shots reference source video clips.
