# Mixing in HyperFrames

Preview and render run the same Web Audio graph, so what plays while scrubbing is what renders. Everything lives in attributes on the `<audio>` or `<video>` element.

## Level and fades

| Attribute                       | Meaning                                                                                                     |
| ------------------------------- | ----------------------------------------------------------------------------------------------------------- |
| `data-volume`                   | Track gain, 1 = 0 dB (valid range `0..3.98`, where `3.98 = +12 dB`)                                         |
| `data-fade-in`, `data-fade-out` | Edge fades in seconds                                                                                       |
| `data-playback-rate`            | Constant speed, 0.1–10, pitch preserved (keep speech within 0.85–1.15); give a video and its paired audio the same value |

A crossfade is two clips on different tracks that overlap, each with a fade.

## `data-automation`: envelopes

```html
<audio
  id="music"
  data-automation='{"version":1,"lanes":[{"target":"volume","points":[{"t":0,"v":1},{"t":2.5,"v":0.35}]}]}'
  …
></audio>
```

- `target` is `volume`, `rate` (a speed ramp, 0.1–10, overrides `data-playback-rate`) or `fx.<nodeId>.<param>`.
- `t` is seconds from the start of the clip, not of the composition. `v` is in the parameter's unit: 0..1 for volume, dB for a gain, Hz for a frequency.
- A `volume` lane multiplies `data-volume` in preview and render, so write the level in one of them: `data-volume="0.5"` under a lane at `0.5` plays at `0.25`.
- A lane holds its first value back to the clip's start and its last value to its end, so a bed that starts before the voice needs an explicit full-level point at `t: 0`.
- `curve` (-1..1) bends the segment leaving a point. 512 points per lane at most.
- Don't also tween `volume` with GSAP on a track that has a volume lane or a `data-volume`; lint flags both.

## `data-fx-chain`: effects

```json
{
  "version": 1,
  "nodes": [
    { "type": "highpass", "id": "n1", "label": "Remove rumble", "params": { "frequency": 80 } },
    {
      "type": "peaking",
      "id": "n2",
      "label": "Clarity",
      "params": { "frequency": 3000, "gain": 2.5, "q": 1 }
    },
    { "type": "limiter", "id": "n3", "params": { "limit": -1 } }
  ]
}
```

- Write the attribute double-quoted with the JSON's quotes as `&quot;`.
- Order is signal order. `id` is what automation targets (`fx.n2.gain`); give every node one, and a `label` when it does a named job. `enabled: false` bypasses a node.
- Effects: `gain`, `highpass`, `lowpass`, `peaking`, `lowshelf`, `highshelf`, `compressor`, `limiter`, `gate`, `saturate`, `delay`, `reverb`, `chorus`, `phaser`, `bitcrush`.
- `compressor`, `limiter`, `gate` and `bitcrush` can't be automated; a lane on them does nothing. Automate a `gain` before them instead.
- Never set `fromCarve` by hand.
- `reverb` and `delay` make the rendered track longer than its source; that is expected.

| It sounds like              | Reach for                                   |
| --------------------------- | ------------------------------------------- |
| Hum, rumble, handling noise | `highpass` at 80 Hz                         |
| Boomy, too close            | `peaking` 200 Hz, −4 dB                     |
| Muffled                     | `peaking` 250 Hz, −3 dB                     |
| Words hard to make out      | `peaking` 3 kHz, +2.5 dB, or duck the music |
| Harsh                       | `peaking` 3.2 kHz, −3 dB                    |
| Peaks clipping              | `limiter` last in the chain                 |

## Music under a voice

On Pi Android, Media3's native PCM audio processor handles smooth ducking automatically without external `ffmpeg` scripts:
- **Automatic ducking**: add `data-auto-duck="true"` on the `<audio>` BGM track (or `"autoDuck": true` in Timeline JSON `audioTracks`) alongside a voice track.
- **Explicit speech windows**: run `media_library` `analyze_audio` on the narration clip to get exact `speechRanges`, then pass them as `duckWindows: [[startMs, endMs], ...]` (or set a `volume` automation lane dropping BGM to ~0.25–0.35 during speech and rising back cleanly afterward).
- **Verify the mix**: run `pimedia media analyze-audio <rendered.mp4>` after rendering to confirm True-Peak stays below −1 dBTP and loudness sits around −16 to −14 LUFS.

## Group roles

Organize audio tracks cleanly by role (`voiceover`, `music`, `sfx`) on separate `data-track-index` lanes so levels and fades stay easy to audit and balance.
