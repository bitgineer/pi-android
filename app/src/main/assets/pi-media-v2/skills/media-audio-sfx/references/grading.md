# Visual Looks & Color Grading in HyperFrames (Pi Android)

Pi Android's Studio engine deliberately does **not** use proprietary GL grading presets (`colorGrade` / `data-grade` / `.cube` LUT CLI resolvers are deprecated/unused). Instead, compose every visual look directly inside HyperFrames HTML using standard, seek-deterministic Web graphics:

- **CSS `filter`** on `<video>`, `<img>`, or a scene wrapper (`brightness()`, `contrast()`, `saturate()`, `sepia()`, `hue-rotate()`, `grayscale()`, `blur()`).
- **SVG `<filter>` + `<feColorMatrix>` / `<feComponentTransfer>` / `<feTurbulence>`** for filmic color curves, duotone splits, directional motion blur, and fixed-seed organic grain.
- **Layered CSS overlays (`mix-blend-mode`)** for soft vignettes (`radial-gradient`), warm/cool color casts (`multiply` / `soft-light` / `overlay`), halation glow (`screen`), and scanlines/halftone.
- **Registry overlay blocks**: install ready-made treatments offline via `pimedia catalog --query "grain|vignette|light-leak|glitch|crt" --json` and `pimedia add <name>`.

## Clean Look Recipes (Standard CSS & SVG)

### Warm Editorial Film
```css
.grade-warm {
  filter: contrast(1.06) saturate(1.08) sepia(0.12) brightness(1.02);
}
.vignette {
  position: absolute;
  inset: 0;
  pointer-events: none;
  background: radial-gradient(circle at center, transparent 58%, rgba(12, 10, 8, 0.36) 100%);
}
```

### Cool High-Contrast Cinema
```css
.grade-cinema {
  filter: contrast(1.12) saturate(0.92) hue-rotate(-6deg) brightness(0.98);
}
```

### Animated Look Transitions (Seek-Safe via GSAP)
Animate CSS custom properties or `filter` on a paused GSAP timeline (`fromTo`), never via `requestAnimationFrame` or CSS wall-clock timers:

```js
tl.fromTo(
  "#hero-wrap",
  { filter: "contrast(1.0) saturate(1.0) brightness(1.0)" },
  { filter: "contrast(1.15) saturate(1.12) brightness(1.04)", duration: 0.8, ease: "power2.out" },
  1.5,
);
```

## Verification Workflow

1. Compare before/after visually with `pimedia still <projectDir> --at 1.0s,3.0s -o verify-grade/`.
2. Check skin tones, highlight detail, and shadow crush at full resolution.
3. Keep text, captions, logos, and UI layers **outside** the graded media wrapper so typography stays crisp and legible.
