# Captions

## Words and timings

- Work from word-level timings `[{ "id": "w0", "text": "Hello", "start": 0.0, "end": 0.5 }, …]` — from a supplied `.srt`/`.vtt`/JSON transcript, an external speech-to-text API, or speech intervals measured via `media_library` `analyze_audio` (`speechRanges`).
- For Chinese, Japanese and other unspaced scripts, split each phrase into short readable chunks (4–12 characters) and spread timing proportionally across them; check characters against the spoken script.
- Drop words that sit inside silent tails (check `media_library` `analyze_audio` silence/speech ranges) and clean out non-word filler tokens before grouping.
- Never put two English words in one timed entry when doing word-by-word highlight animations, and match transcript words to caption words by position, not text, so repeated words take the right time.

## Structure

- One sub-composition host with `data-track-kind="captions"` holds every caption group, so Studio shows them on one captions track.
- Ready-made styles: `pimedia catalog --tag caption-style --json`. An installed one is source you can restyle.

## Groups

- 2–3 words for high energy, 3–5 conversational, 4–6 calm. Break at a sentence end, a pause of 150 ms or more, or the word limit.
- One group visible at a time. A group opens at or before its first word's start and closes at or after its last word's end. A caption at exactly 0 s looks pre-existing: start 0.1–0.3 s in.
- Every group ends with a hard kill after its exit, or a stale group can stay on screen:

```js
tl.to(group, { opacity: 0, duration: 0.12, ease: "power2.in" }, end - 0.12);
tl.set(group, { opacity: 0, visibility: "hidden" }, end);
```

`tl.set` is an instant flip, so setting `visibility` on the group is fine; never tween it on a `.clip`.

## Fit and place

- Size each group to fit: `window.__hyperframes.fitTextFontSize(text, { fontFamily, fontWeight, maxWidth })` returns `{ fontSize }`. Defaults: `maxWidth` 1600 landscape, 900 portrait; base 78, minimum 42, step 2. When a word scales up for emphasis, divide `maxWidth` by that scale.
- A full-width absolute container, centred with text alignment. Never `left: 50%; transform: translateX(-50%)`, which clips at the frame edges.
- `overflow: visible`, not `hidden`, which cuts off scaled words and glows.
- Landscape: 80–120 px from the bottom. Portrait (1080×1920): the bottom edge of the caption at least 672 px from the bottom (y 1248), the lowest every 9:16 safe area allows. Never over the speaker's face; inside the 80% title-safe box.
- Position each group absolutely. In a flex column a group hidden with `visibility: hidden` still takes space, so the next one lands lower. In a stack that accumulates, groups in one block share one exit time, or the stack reflows.
- Fade the group or its words, not both: the opacities multiply and read as a pop. A gradient or `background-clip: text` fill goes on the inner text span, not the transformed container.
- Over footage, choose the blend by the brightness (0–255) behind the text: under 60 `screen`, 60–180 `overlay`, over 180 `normal` with opaque colour. Plain subtitles above brightness 60 get a scrim sized to the text (30–40%), never a full-width bar.
- Footage may already carry burned-in subtitles only mid-clip: scan a 1 fps contact sheet before placing captions.

## Text behind the speaker

- When the user supplies a transparent foreground cutout (`.png` freeze-frame or transparent `.webm` video), stack the base video (`z-index: 1`), the captions (`z-index: 2`), and the cutout wrapper (`z-index: 3`). Shake or punch in the video and the cutout together inside one wrapper.
- Put `data-layout-allow-occlusion` on the cutout wrapper and verify legibility visually with `pimedia still`.
- A big word behind the head reads best 30–55% covered: under about 15% it floats, over about 65% it is eaten. Re-lay out when a content word is 80% covered, or two adjacent words 50% each.
