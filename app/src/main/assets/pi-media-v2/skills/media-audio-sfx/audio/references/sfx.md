# Sound Effects (SFX) — Pi Android Local Library

Pi Android ships a curated **19-sound offline SFX library** (`assets/sfx/` + `manifest.json`) accessible from both Ubuntu PRoot and Termux with zero accounts, zero API keys, and zero network calls.

## CLI Usage

```bash
# List all 19 bundled sound effects (name, duration, description, placement hint)
pimedia sfx list

# Filter by keyword
pimedia sfx list whoosh

# Print the absolute filesystem path to a bundled MP3 (readable directly by `studio`)
pimedia sfx path whoosh-cinematic
```

## Bundled Effects (`assets/sfx/manifest.json`)

- **Transitions & Impacts**: `whoosh`, `whoosh-short`, `whoosh-cinematic`, `impact-bass-1`, `impact-bass-2`, `riser`
- **UI & Micro-interactions**: `click`, `click-soft`, `key-press`, `typing`, `pop`, `ping`, `chime`, `notification`, `sparkle`, `error`
- **Glitch**: `glitch-1`, `glitch-2`, `glitch-3`

## Placing SFX in HyperFrames HTML or Timeline JSON

In HyperFrames HTML, place an `<audio>` element pointing either to the resolved path from `pimedia sfx path <name>` or to a copy inside your project's `assets/sfx/` folder:

```html
<audio
  id="sfx-cut-1"
  src="<resolved-path-from-pimedia-sfx-path>"
  data-start="1.2s"
  data-volume="0.35"
  data-track-index="3"
></audio>
```

Or in a Media3 Timeline JSON `audioTracks` array:

```json
{
  "path": "<resolved-path-from-pimedia-sfx-path>",
  "startMs": 1200,
  "gain": 0.35
}
```

## Spotting & Mixing Rules

- **Volume ~0.35 (`data-volume="0.35"`).** SFX sit underneath narration and BGM — never fight the voice or clip the master mix.
- **Peak alignment.** Use `pimedia media analyze-audio <path>` to inspect where a sound peaks; align the peak 1 frame after the visual impact (light arrives before sound).
- **Riser timing.** `riser` lasts ~10s — trigger it at `climax - duration` (or trim with `data-in`) so its swell lands right on the reveal or drop.
- **Rotate variants.** Alternate `whoosh` / `whoosh-short` / `whoosh-cinematic` or `glitch-1` / `glitch-2` / `glitch-3` rather than repeating the identical file on every cut.
- **Keep SFX on one lane (`data-track-index`).** Only open a second SFX lane when two sound effects overlap in time.
- **Extra sounds.** If a project needs a specialized sound outside the 19 bundled effects, use the user's own local audio file from the workspace or Android Gallery (`media_library` `list` with `kind: "audio"`).
