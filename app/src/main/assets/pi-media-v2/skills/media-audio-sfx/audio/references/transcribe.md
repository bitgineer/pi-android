# Transcription & Speech Timing (Pi Android)

Pi Android does **not** bundle heavy desktop Whisper/Parakeet ASR models inside `pimedia`. To produce word- or phrase-level timings for captions on mobile:

## Avoid `@huggingface/transformers` on Android

Do **not** `npm install @huggingface/transformers` in Termux or Ubuntu PRoot:
- Its native `onnxruntime-node` and `sharp` bindings fail with `EBADPLATFORM` on Android/Termux, and forcing WASM fallback with `whisper-small` or larger models routinely stalls or OOMs on mobile RAM.

## Reliable Local & API Workflows

1. **Use existing `.srt` / `.vtt` / JSON transcripts** supplied by the user whenever available.
2. **Measure speech segments on-device (including speech over BGM)**: run `media_library(action="analyze_audio", source=...)` or `pimedia media analyze-audio <file...>` (batch supported) to extract exact `speechRanges` and `hasSpeechOverMusic`, then align a known script cleanly across spoken intervals.
3. **Offline ASR via `whisper.cpp` (advanced, optional)**: if true offline speech-to-text is required on-device, build/run native `whisper-cli` (`whisper.cpp`, C++ NEON, zero Node/ONNX overhead) with a quantized `ggml-tiny-q5_1.bin` or `ggml-base-q5_1.bin` model on 16 kHz mono WAV extracted by `ffmpeg -i in.mp4 -ar 16000 -ac 1 -c:a pcm_s16le out.wav`.
4. **External ASR API (fastest & highest accuracy)**: if the user has an OpenAI or Groq API key configured in their environment, call their transcription endpoint with `timestamp_granularities[]=word` and normalize into:

```json
[
  { "id": "w0", "text": "Hello", "start": 0.0, "end": 0.5 },
  { "id": "w1", "text": "world.", "start": 0.6, "end": 1.2 }
]
```

## Non-English & CJK Notes

- For Chinese, Japanese, and other unspaced scripts, split lines into readable 4–12 character phrases and distribute timing proportionally by character count within each spoken segment.
- Always clean out hallucinated silence-tail lines and non-word tokens (see `captions/transcript-handling.md`) before wiring caption groups.
