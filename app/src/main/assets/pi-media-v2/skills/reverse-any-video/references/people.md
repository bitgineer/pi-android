# Handling Live-Action & Talking-Head Shots (On-Device)

On Pi Android, live-action footage is edited and composited **locally** using Media3 hardware decode + HyperFrames overlays — there is no built-in cloud re-shoot or heavy ONNX video matting CLI.

## Recommended Local Workflow

1. **Split cleanly on cuts.** Run `media_library` `scene_cuts` on the reference video so each live-action shot has exact `data-in` / `data-out` boundaries. Never stretch a single continuous transform across a jump cut or punch-in.
2. **Keep the original audio sample-accurate.** Reference the original clip once as an `<audio src="<video>" data-start="0s" data-volume="1.0">` track and mark individual trimmed `<video>` segments with `muted playsinline` so cuts never introduce audio pops or drift.
3. **Match framing and camera moves.** Position and scale each `<video>` layer to match the reference framing at the shot's start and end (check with `studio` `still` against reference `frames`), tweening scale/translation with GSAP only where the original camera actually moves. Framing jumps strictly at cuts.
4. **Replacing or cleaning footage.**
   - If the user provides their own replacement clip or photo from Android Gallery (`media_library` `list`), drop it into the matching shot slot with `object-fit: cover` and matching `data-start` / `data-duration`.
   - If the original clip has burned-in text you are replacing, either crop/reframe cleanly if the text sits in a margin, cover it with a matching opaque card/lower-third where appropriate, or let the user know the source clip retains its original burned-in text.
5. **Text behind a subject (pre-cut alpha assets).** If the user supplies a transparent foreground cutout (`.png` for a freeze-frame or transparent `.webm` video), stack the base `<video>` (`z-index: 1`), the headline/caption (`z-index: 2`), and the foreground cutout wrapper (`z-index: 3`) inside one shared camera group so punch-ins move both layers in lockstep.
