# Transcript Guide (Pi Android)

This guide covers transcript formats, mandatory quality checks, and cleanup when authoring HyperFrames captions on Pi Android.

## Supported Transcript Shapes

| Format                | Extension | Source                                                                      | Word-level?       |
| --------------------- | --------- | --------------------------------------------------------------------------- | ----------------- |
| Normalized word array | `.json`   | Hand-authored, script-aligned, or external Whisper API                      | Yes               |
| OpenAI / Groq Whisper | `.json`   | `audio/transcriptions` with `timestamp_granularities[]=word`                | Yes               |
| SRT subtitles         | `.srt`    | Video editors, subtitle tools, YouTube                                      | No (phrase-level) |
| VTT subtitles         | `.vtt`    | Web players, YouTube, transcription services                                | No (phrase-level) |

Target normalized shape consumed by caption compositions:

```json
[
  { "id": "w0", "text": "Hello", "start": 0.0, "end": 0.5 },
  { "id": "w1", "text": "world.", "start": 0.6, "end": 1.2 }
]
```

## Transcript Quality Check (Mandatory)

Before authoring captions, read the transcript and verify timing quality:

| Signal                       | Example                                | Cause                                                                        |
| ---------------------------- | -------------------------------------- | ---------------------------------------------------------------------------- |
| Music note tokens (`♪`, ``) | `{ "text": "♪" }` or `{ "text": "" }` | Recognizer picked up music instead of speech                                 |
| Garbled / nonsense words     | Misheard names or lyrics               | Background noise or music bleed                                              |
| Silent-tail hallucinations   | "Thank you." during trailing silence   | Cross-check against `media_library` `analyze_audio` `speechRanges`           |
| Very short word spans        | `end - start < 0.05`                   | Unreliable timestamp alignment                                               |

### Cleaning a Transcript

Strip non-word entries before building caption groups:

```js
var raw = JSON.parse(transcriptJson);
var words = raw.filter(function (w) {
  if (!w.text || w.text.trim().length === 0) return false;
  if (/^[♪\u266a\u266b\u266c\u266d\u266e\u266f]+$/.test(w.text)) return false;
  if (/^(huh|uh|um|ah|oh)$/i.test(w.text) && w.end - w.start < 0.1) return false;
  return true;
});
```

## Obtaining Timings on Pi Android

1. Check the project folder for an existing `transcript.json`, `.srt`, or `.vtt` file.
2. If you have speech audio without a transcript:
   - Use `media_library` `analyze_audio` (`pimedia media analyze-audio <file>`) to get exact `speechRanges` intervals and align known script lines to spoken segments, **or**
   - Call an external speech-to-text API (e.g. OpenAI or Groq Whisper with `timestamp_granularities[]=word`) if the user has an API key configured, and parse the JSON directly into the normalized word array above.
