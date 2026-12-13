# Voiceover & Narration (Pi Android)

Pi Android does **not** bundle desktop Kokoro/HeyGen TTS CLI commands inside `pimedia`. To include narration in a HyperFrames or Media3 Timeline project on mobile:

## Recommended Sources

1. **User's own voice recording** (highest authenticity): pull from workspace or Android Gallery (`media_library` `list` with `kind: "audio"`).
2. **External TTS API (optional)**: if the user has a Gemini, ElevenLabs, or OpenAI API key configured, generate an `.mp3` or `.wav` narration file into `assets/voice/` and reference it directly.

## Pacing & Mixing Craft

- **Natural delivery pace**: ~2.2 English words/sec (~145–155 wpm) or ~3.5–4.5 Chinese characters/sec; leave breathing room between scenes.
- **Measure first**: run `pimedia media analyze-audio assets/voice/narration.mp3` to check exact duration, integrated LUFS, True-Peak, and `speechRanges`.
- **Duck music automatically**: place BGM at `data-volume="0.20"` with `data-auto-duck="true"` (or pass `duckWindows` from `speechRanges`) so narration stays crystal clear on phone speakers.
- **No silent double-encoding**: attach narration as an `<audio>` element with `data-start` aligned to its scene and `data-fade-in` / `data-fade-out` of `0.05–0.15s` if trimmed mid-file.
