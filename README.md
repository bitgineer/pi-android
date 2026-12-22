<p align="right"><a href="README.zh-CN.md">简体中文</a> · <strong>English</strong></p>

<div align="center">
<img src="brand/pi-readme-icon.png" alt="Pi for Android" width="84" />
<h1>Pi for Android</h1>
<p><strong>A native Android AI coding agent built directly on the official Pi SDK</strong> — Dual-System Linux (Ubuntu 24.04 + Native Termux), 120Hz zero-blur Compose UI, and full upstream Pi 1.11 ecosystem parity.</p>
<p><sub>Third-party Android frontend for the upstream <a href="https://github.com/earendil-works/pi"><strong>Pi Coding Agent</strong></a> (originating from <a href="https://github.com/badlogic/pi-mono"><code>badlogic/pi-mono</code></a>, package <code>@earendil-works/pi-coding-agent</code> 1.11.0). Not affiliated with the official Pi team.</sub></p>
<p>
<a href="https://github.com/heikeyangle-code/pi-android/releases/latest"><img src="https://img.shields.io/github/v/release/heikeyangle-code/pi-android?label=Release&style=flat-square" alt="Latest Release" /></a>
<a href="https://github.com/heikeyangle-code/pi-android/releases"><img src="https://img.shields.io/github/downloads/heikeyangle-code/pi-android/total?label=Downloads&style=flat-square" alt="Total Downloads" /></a>
<a href="https://github.com/heikeyangle-code/pi-android/actions/workflows/ci.yml"><img src="https://img.shields.io/github/actions/workflow/status/heikeyangle-code/pi-android/ci.yml?branch=main&label=CI&style=flat-square" alt="CI Status" /></a>
<a href="https://github.com/heikeyangle-code/pi-android/stargazers"><img src="https://img.shields.io/github/stars/heikeyangle-code/pi-android?label=Stars&style=flat-square" alt="GitHub Stars" /></a>
<a href="LICENSE"><img src="https://img.shields.io/github/license/heikeyangle-code/pi-android?label=License&style=flat-square" alt="MIT License" /></a>
<img src="https://img.shields.io/badge/Pi%20SDK-1.11.0-6366F1?style=flat-square" alt="Pi SDK 1.11.0" />
<img src="https://img.shields.io/badge/Android-8.0%2B%20%7C%20arm64-4B5563?style=flat-square" alt="Android 8.0+ arm64" />
</p>
<p>
<a href="https://github.com/heikeyangle-code/pi-android/releases/latest"><strong>Download Latest APK</strong></a> ·
<a href="#dual-system-linux-ubuntu-2404--native-termux">Dual-System Linux</a> ·
<a href="#real-coding-agent-workspace--pty-terminal">Coding &amp; Terminal</a> ·
<a href="#your-models-7-tier-thinking--tree-branching">Models &amp; /tree</a> ·
<a href="#full-pi-110-ecosystem-mcp--virtual-tui">Ecosystem &amp; TUI</a> ·
<a href="#installation--apk-variants">Install</a>
</p>
</div>

<picture><source media="(prefers-color-scheme: dark)" srcset="docs/assets/hero-en-dark.webp" /><source media="(prefers-color-scheme: light)" srcset="docs/assets/hero-en-light.webp" /><img src="docs/assets/hero-en-light.webp" alt="Pi for Android native Compose UI showing a live coding turn with word-level diffs alongside the Dual-System Ubuntu and Native Termux runtime screen" width="100%" /></picture>

---

## Why Pi for Android?

Most mobile AI apps are thin cloud-chat wrappers with no local execution; running a CLI agent inside a raw terminal emulator gives you shell access, but forces tiny text, awkward touch input, and manual environment setup.

**Pi for Android brings the upstream [Pi Coding Agent](https://github.com/earendil-works/pi) (`@earendil-works/pi-coding-agent` 1.11.0) natively to Android — without rewriting its core or locking you into a walled garden:**

- **Official Pi 1.11.0 Core, 100% Desktop Parity**: Runs `@earendil-works/pi-coding-agent` directly over a typed JSONL frame protocol. Zero forced sub-agents or opinionated prompt bloat — your `~/.pi/agent/` extensions, skills, prompt templates, MCP servers, keybindings, and theme JSONs work just like on desktop.
- **Dual-System Linux (Ubuntu 24.04 + Native Zero-Overhead Termux)**: Ships ready to run with **Ubuntu 24.04 ARM64** (`TAWCROOT v8` / `PRoot` / `Proroot` / Root `Chroot`) **plus** an optional one-tap **Built-in Native Bionic Termux Second System** that executes directly on the Android kernel with zero container translation overhead.
- **Native 120Hz Mobile Coding Craft**: Zero-blur ceramic Jetpack Compose UI, **AndroidX Navigation 3** dual-page Predictive Back, floating dual-capsule header, two-layer monoblock composer with Steer/Follow-up queueing, word-level inline diffs, multi-tab PTY terminal, and a **Mobile Virtual TUI** for desktop Pi extensions.
- **Model Freedom & Local Sovereignty**: Sign in via OAuth, API keys, or custom relays (`models.json` with JSONC comments, automatic silent catalog capability sync, and live `session.model` hot-sync). Conversations stay on-device in standard JSONL with `/tree` branching.

---

## Dual-System Linux: Ubuntu 24.04 + Native Termux

One app, two cleanly isolated Linux environments — switchable in one tap from **Settings → Runtime & Dual-System**, with automatic rollback if a boot fails:

<picture><source media="(prefers-color-scheme: dark)" srcset="docs/assets/scene-dual-system-en-dark.webp" /><source media="(prefers-color-scheme: light)" srcset="docs/assets/scene-dual-system-en-light.webp" /><img src="docs/assets/scene-dual-system-en-light.webp" alt="Dual-System switcher between Ubuntu 24.04 and Native Termux, 4 container engines with hardlink-deduped storage, and built-in multi-tab PTY terminal" width="100%" /></picture>

| Dimension | Ubuntu 24.04 Container (Bundled Default) | Built-in Termux Second System (Optional One-Tap) |
| :--- | :--- | :--- |
| **Execution Layer** | `ubuntu-base 24.04.3 arm64` (`glibc`), launched via container backend | Native Android **Bionic** binaries relocated in-place (`com.termux/files` → `app.pi/files/tmx`, exact 16-byte match) and executed directly by the Android kernel |
| **Runtime Engine** | 4 engines: single-process seccomp **`TAWCROOT v8`**, **`PRoot`**, **`Proroot`**, and **Root `Chroot`** | **Zero container translation & zero `ptrace` overhead** — near bare-metal speed |
| **Toolchain & Packages** | Standard Ubuntu `apt` / `glibc` (broadest Linux binary, Python wheel, and Node compatibility) | Termux `pkg` / `apt` with automatic ELF relocation hook, POSIX permission self-healing, and prebuilt runtime bundling `nodejs-lts`, `npm`, `git`, `ripgrep`, `fd` |
| **Isolation & Sharing** | Separate `$HOME/.pi/agent` & `$HOME/projects` | Separate `$HOME/.pi/agent` & `$HOME/projects`; both share `/sdcard` and the built-in multi-tab PTY terminal |

---

## Real Coding Agent, Workspace & PTY Terminal

Point Pi at any internal project or external folder so the agent can read files, apply edits with word-level inline diffs, and run tests while you steer or queue follow-ups mid-turn — or drop straight into the built-in **multi-tab PTY terminal** with an extended hardware/touch key bar (`ESC`, `TAB`, `CTRL`, `ALT`, arrows).

<picture><source media="(prefers-color-scheme: dark)" srcset="docs/assets/scene-coding-workspace-en-dark.webp" /><source media="(prefers-color-scheme: light)" srcset="docs/assets/scene-coding-workspace-en-light.webp" /><img src="docs/assets/scene-coding-workspace-en-light.webp" alt="Live coding turn with word-level diff and Steer/Follow-up queue, native workspace with Session Changes sheet, and syntax-highlighted code viewer" width="100%" /></picture>

- **Real-Time Tool Cards & Queueing**: Clean ceramic thinking cards with colored thinking-tier rails, compact `Read` / `Edit` / `Write` / `Grep` / `Bash` cards (suppressing noisy `exit code 0`), and live **Steer** / **Follow-up** controls without stopping a running turn.
- **Native Workspace & Session Changes**: O(1) directory browsing, automatic UTF-8 / UTF-16 / GB18030 detection, chunked streaming for large files, native **Code / PDF / SVG / ZIP·JAR·APK / HTML** previews, and an on-demand **Changed This Session** diff drawer.
- **Always-On Foreground Keep-Alive**: Long turns and builds stay alive in the background via a foreground service + WakeLock with a minimal live status notification.

---

## Your Models, 7-Tier Thinking & `/tree` Branching

Full alignment with Pi 1.11's `ModelRuntime` registry and `SettingsManager` — no cloud account or vendor lock-in:

<picture><source media="(prefers-color-scheme: dark)" srcset="docs/assets/scene-models-tree-en-dark.webp" /><source media="(prefers-color-scheme: light)" srcset="docs/assets/scene-models-tree-en-light.webp" /><img src="docs/assets/scene-models-tree-en-light.webp" alt="Unified Models and Providers screen with 7-tier thinking ramp, redesigned custom provider editor with silent catalog sync, and dark /tree session branching screen" width="100%" /></picture>

- **OAuth, API Keys & Custom Relays**: Connect subscription accounts via OAuth (with `signedInLabel` badges), API keys, or any OpenAI / Anthropic / Gemini (including **`google-interactions`**) endpoint.
- **Silent Catalog Sync & Live Hot-Sync**: Reads JSONC `models.json`, preserves extra input modalities (e.g. `audio`) and `CompatForm.supportsStrictMode`, silently enriches fetched/custom models from Pi's built-in catalog, and hot-syncs `session.model` immediately on save without restarting.
- **7-Tier Thinking Ramp & `/tree` Branching**: Preserves upstream `reasoning_levels` / `thinkingLevelMap` (`off` → `minimal` → `low` → `medium` → `high` → `xhigh` → `max`), model `label` / `rank` search & sorting, flat O(N) `/tree` session branching with leaf rewind, `/fork`, `/clone`, `/share`, `/export`, and `/compact`.

---

## Full Pi 1.11 Ecosystem, MCP & Virtual TUI

Because Pi for Android runs the official `@earendil-works/pi-coding-agent` SDK directly, the upstream ecosystem works out of the box:

<picture><source media="(prefers-color-scheme: dark)" srcset="docs/assets/scene-ecosystem-tui-en-dark.webp" /><source media="(prefers-color-scheme: light)" srcset="docs/assets/scene-ecosystem-tui-en-light.webp" /><img src="docs/assets/scene-ecosystem-tui-en-light.webp" alt="Pi 1.11 Resources Hub, MCP 2026-07-28 servers with Code Mode and Pending Namespaces, and Mobile Virtual TUI rendering an 80-column desktop extension grid" width="100%" /></picture>

- **Desktop `~/.pi` Parity**: Manage Extensions, Skills, Prompt Templates, portable Theme JSONs, and validated `keybindings.json` directly from **Resources Hub** — with project-level `.pi/settings.json` strictly isolated from global `settings.json`.
- **MCP `2026-07-28` & Non-Blocking Code Mode**: Supports stateless MCP protocol `2026-07-28`, Pi 1.11 `registerPendingNamespace()` (unready MCP servers never stall startup), and Code Mode orchestration.
- **Mobile Virtual TUI**: Desktop Pi terminal extensions render into an 80-column cell grid with smooth horizontal scroll, ANSI colors, clickable links, floating widgets, and extracted touch action chips above the composer.

---

## Comparison

| Aspect | Cloud Chat Apps | Termux + CLI `pi` | Pi for Android |
| :--- | :--- | :--- | :--- |
| **Official Pi Core** | None | Upstream CLI | **Official Pi 1.11.0 SDK** (`@earendil-works/pi-coding-agent`) with 100% `~/.pi` parity |
| **Local Linux Runtime** | No local runtime | Manual Termux setup only | **Dual-System Ubuntu 24.04 (4 engines) + Native Termux**, zero manual setup |
| **Mobile Coding UX** | Chat bubbles only | Narrow terminal text | **120Hz zero-blur Compose**, Navigation 3, word-level diffs, multi-tab PTY & native viewers |
| **Models & History** | Cloud accounts & logs | Manual JSON editing | Local JSONL; OAuth, JSONC `models.json`, silent catalog sync, hot-sync, 7-tier thinking & `/tree` |
| **Desktop Pi Extensions** | Incompatible | Awkward on touchscreens | **Mobile Virtual TUI** (80-col floor, smooth scroll, clickable links & touch chips) |

---

## Installation & APK Variants

**Requirements**: Android 8.0 (API 26)+ on `arm64-v8a`. **No Root and no separate Termux app required.**

> [!NOTE]
> **Which APK should I install?** Because Android 10+ W^X rules restrict executing binaries from app-private storage when `targetSdk >= 29`, the **Built-in Native Termux Second System** is only available on **`sideload28` (`targetSdk = 28`)**. Most users should install **`pi-android-*-sideload28-arm64.apk`**. The `modern36` (`targetSdk = 36`) build supports Ubuntu 24.04 containers on strict Android 15/16 sandbox environments without built-in Termux.

### Quick Start

1. Download **`pi-android-*-sideload28-arm64.apk`** from [GitHub Releases](https://github.com/heikeyangle-code/pi-android/releases/latest) and install it.
2. Launch the app and wait briefly while the bundled Ubuntu 24.04 + Node.js + Pi 1.11.0 runtime unpacks.
3. Open **Settings → Models & Providers** to sign in with OAuth, add an API key, or configure a custom relay.
4. *(Optional)* Switch to or deploy **Termux Native** in **Settings → Runtime & Dual-System**. Future updates install in place via **Settings → App Updates** without wiping sessions or packages.

---

## Frequently Asked Questions

<details>
<summary>1. What is the relationship with the upstream Pi repository?</summary>

Pi for Android is a third-party native Android client built directly on top of the official upstream Pi Coding Agent ([`earendil-works/pi`](https://github.com/earendil-works/pi), originally [`badlogic/pi-mono`](https://github.com/badlogic/pi-mono), npm package `@earendil-works/pi-coding-agent` 1.11.0). Instead of reimplementing an agent loop in Kotlin, a thin Node.js `sdk-host` invokes the official SDK verbatim so upstream features, extensions, and `~/.pi` configs stay compatible.

</details>

<details>
<summary>2. Do Ubuntu and Built-in Termux interfere with each other?</summary>

No. Both systems keep strictly isolated roots, package managers (`apt`/glibc vs `pkg`/Bionic), and user directories (`~/.pi/agent` and `~/projects`), while sharing `/sdcard` and the built-in PTY terminal.

</details>

<details>
<summary>3. Why aren't web search or sub-agents hardcoded into the app?</summary>

Following Pi's minimalist philosophy, the app avoids forcing opinionated workflows or wasting context tokens. Install any upstream Pi extension, skill, or MCP server — or ask Pi in chat to write or install one for you.

</details>

<details>
<summary>4. How do I choose among Ubuntu's four engines (TAWCROOT / PRoot / Proroot / Chroot)?</summary>

**TAWCROOT (v8)** (open-source single-process seccomp, built from source in CI) is fast and handles multi-threaded Node.js cleanly; **PRoot** offers the widest device compatibility; **Proroot** is an optional low-overhead alternative; **Chroot (Root)** delivers native speed on rooted devices with automatic mount cleanup. See [docs/runtime-engines.md](docs/runtime-engines.md).

</details>

<details>
<summary>5. Where is data stored, and why is it not on Google Play?</summary>

All sessions (JSONL), settings, and credentials stay locally on your phone with zero telemetry or ad SDKs. The recommended `sideload28` build pins `targetSdk = 28` so Android 10+ allows executing local Linux binaries, which conflicts with Google Play's target API policy; both APK variants use a fixed sideload key for seamless in-place upgrades.

</details>

---

## Additional Built-In & Optional Capabilities

Beyond core coding, dual-system Linux, and Pi ecosystem support, the app also ships a few secondary conveniences (all on-device extensions are **disabled by default with 0 prompt tokens**):

<picture><source media="(prefers-color-scheme: dark)" srcset="docs/assets/scene-themes-reading-en-dark.webp" /><source media="(prefers-color-scheme: light)" srcset="docs/assets/scene-themes-reading-en-light.webp" /><img src="docs/assets/scene-themes-reading-en-light.webp" alt="OKLab Theme Studio presets and offline Markdown, MathJax 4, and Mermaid 12 rendering" width="100%" /></picture>

- **OKLab Theme Studio & Offline Rich Reading**: Built-in OKHSL/OKLab synthesizer for all 59 portable Pi Theme JSON tokens (`Carbon`, `Warm Ink`, `Tokyo Night`, `Rosé Pine`, `Flexoki`, `Catppuccin`, `OLED`), plus offline Markdown, **MathJax 4**, **Mermaid 12**, **Copy Studio**, and Android System Share Target (`ACTION_SEND`).
- **Optional On-Device Extensions** *(Settings → Device Capabilities — off by default, 0 prompt tokens until enabled)*:
  - `web_browser` — Dual-mode GPU Chromium Agent Browser: runs quietly in the background or follows live in a **draggable, resizable Floating Window** (with one-tap full-screen expansion, floating multi-tab switcher, steady Take Over / Hand Back controls, and zero page reload). Uses **compact ARIA ref trees** (`e1`/`e2`… across deep SPAs, Shadow DOM, and same-origin `<iframe>`s with active-modal auto-scoping, `query` filtering, and ref-shift-tolerant `diff`), actionability/occlusion guards (`click`/`hover`/`check`/`uncheck`/`type` incl. `contenteditable`), **full-viewport GPU WebGL screenshots** regardless of floating window size, Set-of-Mark `annotate`, `request_user` login/CAPTCHA handoff, Desktop/Mobile switching, JS `eval`, and vector PDF. Also openable anytime from Chat's `⋯` menu.
  - `android_shizuku` — Official Shizuku AIDL `UserService` for ADB/Root shell commands.
  - `media_library` & `studio` — Optional MediaStore inspection, Media3 hardware video/audio pipeline, HyperFrames OES rendering, and `pimedia` CLI (auto-linking built-in media skills only when enabled).

---

## Data, Permissions & Security

- **Zero telemetry**: No analytics or ad SDKs. Network traffic goes strictly to your configured model providers, MCP servers, package mirrors, and manual GitHub Release update checks.
- **Symlink-safe & loopback-isolated**: Session export/library commands enforce symlink-safe path containment; optional device capabilities communicate only over `127.0.0.1` with a per-session 256-bit Bearer token and write-ahead JSONL audit logs.
- **Permissions**: `INTERNET` (model APIs), `FOREGROUND_SERVICE` + `WAKE_LOCK` + `POST_NOTIFICATIONS` (background turn keep-alive), `MANAGE_EXTERNAL_STORAGE` (only if you pick an external folder as a workspace), and optional media/Shizuku permissions only when explicitly enabled.

---

## For Developers

<details>
<summary>Architecture overview, technical docs, CI guards, and building from source</summary>

### Architecture

```mermaid
flowchart TB
    A["Android Native UI (Kotlin · Jetpack Compose · Navigation 3)"]
    B["Virtual TUI · Multi-Tab PTY · Native Viewers · Offline Markdown/MathJax/Mermaid"]
    C["Typed JSONL Frame Protocol (seq · epoch · backpressure)"]
    D["Node.js SDK Host (host.bundle.mjs + builtin:pi-android-bridge)"]
    E["Official @earendil-works/pi-coding-agent 1.11.0 SDK"]
    F1["System 1: Ubuntu 24.04 ARM64 / Node 24\n(TAWCROOT v8 · PRoot · Proroot · Root Chroot)"]
    F2["System 2: Built-in Native Bionic Termux\nZero Container Overhead · 16-Byte ELF Relocation"]

    A --> B --> C <--> D --> E
    D --> F1
    D --> F2
```

- **Docs**: [Architecture](docs/sdk-host/architecture.md) · [Wire Protocol](docs/sdk-host/protocol.md) · [SDK Upgrading](docs/sdk-host/upgrading.md) · [Runtime Engines](docs/runtime-engines.md) · [AGENTS.md](AGENTS.md)
- **CI Gates (6 jobs per push)**: `tawcroot` NDK build, `SDK Host` contract + 394 runtime checks (including cold-start `import-audit`), `Static safety guards` (cold-start & i18n checks), `JVM unit tests`, `APK modern36`, and `APK sideload28`.

### Building from Source

```bash
git clone https://github.com/heikeyangle-code/pi-android.git
cd pi-android

# 1. Run SDK host checks, startup guards, and unit tests
node tools/sdk-host/contract.mjs
node tools/sdk-host/test.mjs
node tools/check-startup-perf.mjs
./gradlew :protocol:test :app:testDebugUnitTest

# 2. Fetch runtime bundles and assemble Release APK
node tools/fetch-runtime.mjs
./gradlew :app:assembleSideload28Release
# or ./gradlew :app:assembleModern36Release
```

</details>

## License & Acknowledgements

Released under the [MIT License](LICENSE). Bundled third-party components are distributed under their respective licenses (see **Settings → Open-Source Licenses** or [app/src/main/assets/licenses/](app/src/main/assets/licenses/)).

- **Upstream Origin**: **[earendil-works/pi](https://github.com/earendil-works/pi)** (originally **[badlogic/pi-mono](https://github.com/badlogic/pi-mono)**) / **`@earendil-works/pi-coding-agent`** — core agent runtime, tools, extensions, and MCP.
- **[Termux](https://github.com/termux)** (`terminal-emulator`, `terminal-view`, `proot`, Bionic packages), **[wmww/tawc](https://github.com/wmww/tawc)** (`tawcroot`), and **[proroot](https://github.com/coderredlab/proroot)**.
- **[AndroidX Navigation 3](https://developer.android.com/guide/navigation)**, **[Jetpack Media3](https://developer.android.com/media/media3)**, **[AndroidX WebKit](https://developer.android.com/jetpack/androidx/releases/webkit)**, **[Shizuku API](https://github.com/RikkaApps/Shizuku-API)**, **[Mermaid](https://github.com/mermaid-js/mermaid)**, **[MathJax](https://github.com/mathjax/MathJax)**, and bundled fonts (IBM Plex Sans SC, JetBrains Mono, Geist Mono, Source Han Serif CN, LXGW WenKai).
