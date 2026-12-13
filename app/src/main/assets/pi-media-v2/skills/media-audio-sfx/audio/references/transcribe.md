# Transcription & Speech Timing (Pi Android)

Pi Android does **not** bundle heavy desktop Whisper/Parakeet ASR models inside `pimedia`. To produce word- or phrase-level timings for captions on mobile:

## Local Timing Workflow

1. **Use existing `.srt` / `.vtt` / JSON transcripts** supplied by the user whenever available.
2. **Measure speech segments on-device**: run `pimedia media analyze-audio <file>` (or `media_library` `analyze_audio`) to extract exact `speechRanges` (start/end ms of spoken phrases) and align a known script cleanly across spoken intervals.
3. **External ASR API (optional)**: if the user has an OpenAI or Groq API key configured in their environment, call their transcription endpoint with `timestamp_granularities[]=word` and normalize into:

```json
[
  { "id": "w0", "text": "Hello", "start": 0.0, "end": 0.5 },
  { "id": "w1", "text": "world.", "start": 0.6, "end": 1.2 }
]
```

## Non-English & CJK Notes

- For Chinese, Japanese, and other unspaced scripts, split lines into readable 4–12 character phrases and distribute timing proportionally by character count within each spoken segment.
- Always clean out hallucinated silence-tail lines and non-word tokens (see `captions/transcript-handling.md`) before wiring caption groups.
