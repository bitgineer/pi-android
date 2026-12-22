<p align="right"><strong>简体中文</strong> · <a href="README.md">English</a></p>

<div align="center">
<img src="brand/pi-readme-icon.png" alt="Pi for Android" width="84" />
<h1>Pi for Android</h1>
<p><strong>基于官方 Pi SDK 的原生 Android AI 编程与全能 Agent 客户端</strong> —— Ubuntu 24.04 + 原生 Termux 双系统 Linux、零模糊 120Hz Compose 界面、100% 互通上游 Pi 1.11 生态。</p>
<p><sub>致敬并直调始祖项目 <a href="https://github.com/earendil-works/pi"><strong>Pi Coding Agent</strong></a>（源自 <a href="https://github.com/badlogic/pi-mono"><code>badlogic/pi-mono</code></a>，核心包 <code>@earendil-works/pi-coding-agent</code> 1.11.0）的第三方 Android 客户端，非官方出品。</sub></p>
<p>
<a href="https://github.com/heikeyangle-code/pi-android/releases/latest"><img src="https://img.shields.io/github/v/release/heikeyangle-code/pi-android?label=%E6%9C%80%E6%96%B0%E7%89%88%E6%9C%AC&style=flat-square" alt="最新版本" /></a>
<a href="https://github.com/heikeyangle-code/pi-android/releases"><img src="https://img.shields.io/github/downloads/heikeyangle-code/pi-android/total?label=%E4%B8%8B%E8%BD%BD%E9%87%8F&style=flat-square" alt="总下载量" /></a>
<a href="https://github.com/heikeyangle-code/pi-android/actions/workflows/ci.yml"><img src="https://img.shields.io/github/actions/workflow/status/heikeyangle-code/pi-android/ci.yml?branch=main&label=CI&style=flat-square" alt="CI 状态" /></a>
<a href="https://github.com/heikeyangle-code/pi-android/stargazers"><img src="https://img.shields.io/github/stars/heikeyangle-code/pi-android?label=Stars&style=flat-square" alt="GitHub Stars" /></a>
<a href="#社区与-qq-交流群"><img src="https://img.shields.io/badge/QQ%E4%BA%A4%E6%B5%81%E7%BE%A4-1136663743-12B7F5?style=flat-square&logo=tencentqq&logoColor=white" alt="QQ 交流群 1136663743" /></a>
<a href="LICENSE"><img src="https://img.shields.io/github/license/heikeyangle-code/pi-android?label=%E8%AE%B8%E5%8F%AF%E8%AF%81&style=flat-square" alt="MIT 许可证" /></a>
<img src="https://img.shields.io/badge/Pi%20SDK-1.11.0-6366F1?style=flat-square" alt="Pi SDK 1.11.0" />
<img src="https://img.shields.io/badge/Android-8.0%2B%20%7C%20arm64-4B5563?style=flat-square" alt="支持 Android 8.0 及以上 arm64 设备" />
</p>
<p>
<a href="https://github.com/heikeyangle-code/pi-android/releases/latest"><strong>下载最新 APK</strong></a> ·
<a href="#双系统-linuxubuntu-2404--原生零开销-termux">双系统 Linux</a> ·
<a href="#原生编码工作区与多标签-pty-终端">编码与终端</a> ·
<a href="#模型自由7-档思考深度与-tree-分支">模型与 /tree</a> ·
<a href="#完整-pi-110-生态mcp-与移动虚拟-tui">生态与虚拟 TUI</a> ·
<a href="#社区与-qq-交流群">QQ 群（1136663743）</a>
</p>
</div>

<picture><source media="(prefers-color-scheme: dark)" srcset="docs/assets/hero-zh-dark.webp" /><source media="(prefers-color-scheme: light)" srcset="docs/assets/hero-zh-light.webp" /><img src="docs/assets/hero-zh-light.webp" alt="Pi for Android 原生 Compose 主界面展示实时编码回合、字级 Diff 与双系统 Linux 运行环境" width="100%" /></picture>

---

## 为什么选择 Pi for Android？

大多数手机 AI 应用只是无法操作本机的「云端聊天套壳」；而在纯终端里手敲 CLI Agent，又免不了窄屏小字、触控别扭和繁琐的环境折腾。

**Pi for Android 直接将始祖库 [Pi Coding Agent](https://github.com/earendil-works/pi)（`@earendil-works/pi-coding-agent` 1.11.0）搬进原生 Android 界面，不魔改内核、不设封闭围墙：**

- **直调官方 Pi 1.11.0 内核，桌面生态 100% 互通**：通过强类型 JSONL 帧协议直接驱动官方 SDK。保持 Pi 的极简哲学——**不强塞**子代理或默认搜索浪费 Token，桌面端的 `~/.pi/agent/` 扩展、技能、提示模板、MCP、快捷键与主题 JSON 拿来即用。
- **双系统 Linux（Ubuntu 24.04 + 原生零开销 Termux）**：开箱内置完整 **Ubuntu 24.04 ARM64**（支持 `TAWCROOT v8` / `PRoot` / `Proroot` / Root `Chroot` 四引擎），并支持一键部署**内置原生 Bionic Termux 第二系统**——零容器系统调用翻译开销，内核直跑。
- **零模糊 120Hz 原生移动端编码体验**：陶瓷质感 Jetpack Compose 界面、**AndroidX Navigation 3** 双页预测返回手势、悬浮双胶囊顶栏、两层一体悬浮输入框（支持流式中 **Steer 引导 / Follow-up 后续** 排队）、字级内联 Diff、多标签 PTY 终端与桌面扩展**移动虚拟 TUI**。
- **模型自主与纯本机数据主权**：支持 OAuth 登录、API Key 与任意自定义中转（支持 JSONC 注释 `models.json`、内置模型目录静默自动能力补全与保存即热同步 `session.model`），对话以标准 JSONL 留在手机本机，随时 `/tree` 分支回溯。

---

## 双系统 Linux：Ubuntu 24.04 + 原生零开销 Termux

一台手机、两种完整 Linux 运行哲学，在 **设置 → 引擎与运行环境** 中一键切换、严格隔离，并在启动异常时自动回滚：

<picture><source media="(prefers-color-scheme: dark)" srcset="docs/assets/scene-dual-system-zh-dark.webp" /><source media="(prefers-color-scheme: light)" srcset="docs/assets/scene-dual-system-zh-light.webp" /><img src="docs/assets/scene-dual-system-zh-light.webp" alt="Ubuntu 24.04 与原生 Termux 双系统切换、四引擎与硬链去重存储、内置多标签 PTY 终端" width="100%" /></picture>

| 对比维度 | Ubuntu 24.04 容器系统（默认开箱即用） | 内置 Termux 第二系统（可选一键部署） |
| :--- | :--- | :--- |
| **底层运行机制** | `ubuntu-base 24.04.3 arm64`（`glibc`），经由容器引擎运行 | Android 原生 **Bionic** 二进制，经 **16 字节精准原地 ELF 重定位**（`com.termux/files` → `app.pi/files/tmx`）由内核直接执行 |
| **运行时引擎** | 4 种可选：单进程 seccomp **`TAWCROOT v8`**、**`PRoot`**、**`Proroot`**、**Root `Chroot`** | **零容器转换、零 `ptrace` 拦截开销**，原生接近裸机性能 |
| **包管理与工具链** | 标准 Ubuntu `apt` / `glibc`（通用 Linux 二进制、Python wheel、Node 工具链兼容性最好） | Termux `pkg` / `apt`（内置自动重定位钩子与 POSIX 权限自愈，预构建包自带 `nodejs-lts`、`npm`、`git`、`ripgrep`、`fd`） |
| **隔离与互通** | 独立 `$HOME/.pi/agent` 与 `$HOME/projects` | 独立 `$HOME/.pi/agent` 与 `$HOME/projects`；双系统共享 `/sdcard` 与内置多标签 PTY 终端 |

---

## 原生编码工作区与多标签 PTY 终端

选中任意内部项目或手机外部目录，AI 即可直接读写文件、展示字级内联 Diff 并运行测试；你既可以在生成过程中实时「引导」或排队「后续」指令，也可以随时切进内置**多标签 PTY 终端**（带 `ESC / TAB / CTRL / ALT / 方向键` 扩展按键栏）亲自上手。

<picture><source media="(prefers-color-scheme: dark)" srcset="docs/assets/scene-coding-workspace-zh-dark.webp" /><source media="(prefers-color-scheme: light)" srcset="docs/assets/scene-coding-workspace-zh-light.webp" /><img src="docs/assets/scene-coding-workspace-zh-light.webp" alt="实时编码回合与字级 Diff、原生工作区与本会话改动抽屉、语法高亮代码阅读器" width="100%" /></picture>

- **清爽工具卡与实时排队**：陶瓷思考卡配思考深度色阶左轨，`Read` / `Edit` / `Write` / `Grep` / `Bash` 卡片自动隐藏冗余 `exit code 0`，流式运行中直接支持 **Steer 引导** 与 **Follow-up 后续** 排队。
- **全能工作区与「本会话改动」**：O(1) 极速目录浏览、UTF-8 / UTF-16 / GB18030 自动编码识别、超大文件流式分块阅读、原生 **代码 / PDF / SVG / ZIP·JAR·APK / HTML** 预览，以及随时拉起的「本会话改动」内联 Diff 抽屉。
- **全程前台保活**：长回合编码与构建任务自动受前台服务与唤醒锁护航，通知栏极简汇报实时状态，切后台不中断。

---

## 模型自由、7 档思考深度与 `/tree` 分支

完整对齐 Pi 1.11 `ModelRuntime` 统一供应商注册表与 `SettingsManager` 语义，无云端账号绑定：

<picture><source media="(prefers-color-scheme: dark)" srcset="docs/assets/scene-models-tree-zh-dark.webp" /><source media="(prefers-color-scheme: light)" srcset="docs/assets/scene-models-tree-zh-light.webp" /><img src="docs/assets/scene-models-tree-zh-light.webp" alt="统一模型与供应商管理、自定义代理编辑器与自动目录补全、深色 /tree 会话分支树" width="100%" /></picture>

- **OAuth、API Key 与任意中转**：支持订阅账号 OAuth 登录（展示 `signedInLabel` 状态标识）、API Key，以及任意 OpenAI / Anthropic / Gemini（含最新 **`google-interactions`** 协议）兼容中转。
- **静默目录补全 & 保存即热同步**：原生兼容带 JSONC 注释的 `models.json`，保留 `audio` 等扩展模态与 `CompatForm.supportsStrictMode`；拉取或配置模型时自动按 Pi 内置目录静默补全能力，保存后立即热同步当前会话 `session.model`，无需重启或重切模型。
- **7 档思考深度 & `/tree` 分支回溯**：完整保留上游 `reasoning_levels` / `thinkingLevelMap`（`off` → `minimal` → `low` → `medium` → `high` → `xhigh` → `max`），支持模型 `label` / `rank` 检索与排序、扁平 O(N) `/tree` 会话分支树与叶子回退编辑，以及 `/fork`、`/clone`、`/share`、`/export`、`/compact`。

---

## 完整 Pi 1.11 生态、MCP 与移动虚拟 TUI

底层直接运行官方 `@earendil-works/pi-coding-agent` 1.11.0 SDK，完整承接桌面端生态能力：

<picture><source media="(prefers-color-scheme: dark)" srcset="docs/assets/scene-ecosystem-tui-zh-dark.webp" /><source media="(prefers-color-scheme: light)" srcset="docs/assets/scene-ecosystem-tui-zh-light.webp" /><img src="docs/assets/scene-ecosystem-tui-zh-light.webp" alt="Pi 1.11 资源中心、MCP 2026-07-28 与 Code Mode 管理、移动虚拟 TUI 80 列桌面扩展面板" width="100%" /></picture>

- **与桌面 `~/.pi` 100% 互通**：在资源中心统一管理扩展、技能、提示模板、主题 JSON 与经过校验的 `keybindings.json`；项目级 `.pi/settings.json` 与全局 `settings.json` 严格隔离，互不污染。
- **MCP `2026-07-28` 与非阻塞 Code Mode**：支持无状态 MCP `2026-07-28` 协议、Pi 1.11 `registerPendingNamespace()`（未就绪服务器不阻塞启动）以及 Code Mode 脚本编排。
- **移动虚拟 TUI**：桌面端 Pi 扩展绘制的字符面板与状态栏直接投影为 80 列虚拟 TUI 网格，支持丝滑横滑、ANSI 配色、可点链接、悬浮 Widget 与自动提取的触控快捷按键芯片。

---

## 方案对比

| 维度 | 云端聊天套壳 App | Termux + 命令行 `pi` | Pi for Android |
| :--- | :--- | :--- | :--- |
| **官方 Pi 内核** | 无 | 上游命令行 | **直调官方 Pi 1.11.0 SDK**，100% 兼容上游 `~/.pi` 生态 |
| **本地 Linux 环境** | 无本机运行环境 | 仅 Termux，需手动配置 | **Ubuntu 24.04（4 引擎）+ 原生 Termux 双系统**，开箱即用 |
| **移动端编码体验** | 仅聊天框 | 窄屏纯终端滚动 | **120Hz 零模糊 Compose**、Navigation 3、字级 Diff、多标签 PTY 与原生预览 |
| **模型与数据主权** | 多在云端 | 纯手改 JSON 配置 | 纯本机 JSONL；OAuth、JSONC `models.json`、自动目录补全、热同步、7 档思考与 `/tree` |
| **桌面 Pi 扩展界面** | 不兼容 | 触屏操作不便 | **移动虚拟 TUI**（80 列下限 + 丝滑横滑 + 快捷动作芯片） |

---

## 安装与版本选择

**系统要求**：Android 8.0（API 26）及以上、`arm64-v8a` 64 位设备。**无需 Root，无需提前安装 Termux。**

> [!NOTE]
> **安装包怎么选？** 受 Android 10+ W^X 安全策略限制，**内置原生 Termux 第二系统仅支持 `sideload28`（`targetSdk = 28`）**；`modern36`（`targetSdk = 36`）可正常使用 Ubuntu 24.04 容器，但不支持内置 Termux。绝大多数用户直接下载 **`pi-android-*-sideload28-arm64.apk`** 即可。

### 快速上手

1. 前往 [GitHub Releases](https://github.com/heikeyangle-code/pi-android/releases/latest) 下载 **`pi-android-*-sideload28-arm64.apk`** 并安装。
2. 首次打开稍等片刻，应用会自动解包内置 Ubuntu 24.04 + Node.js + Pi 1.11.0 运行时。
3. 前往 **设置 → 模型与供应商**，通过 OAuth 登录、填写 API Key 或配置自定义中转即可开始使用。
4. *（按需）* 前往 **设置 → 引擎与运行环境** 一键部署或切换至 **原生 Termux**；后续可在 **设置 → 应用更新** 原地覆盖升级，不丢会话与环境。

---

## 社区与 QQ 交流群

欢迎加入 **Pi for Android 用户交流群**，一起反馈 Bug、交流双系统玩法与自定义 Pi 扩展！

<div align="center">

<img src="docs/assets/qq-group-qr.jpg" alt="Pi for Android QQ 交流群二维码（群名：pi，群号：1136663743）" width="240" />

| 交流群名称 | QQ 群号（直接复制搜索加入） | 讨论内容 |
| :---: | :---: | :--- |
| **pi** | **`1136663743`** | 新版抢先体验 · 双系统 / 侧载答疑 · Pi 扩展与技能分享 |

</div>

- **QQ 群号**：`1136663743`（群名：`pi`） · **问题反馈**：[GitHub Issues](https://github.com/heikeyangle-code/pi-android/issues) · **历史版本**：[GitHub Releases](https://github.com/heikeyangle-code/pi-android/releases)

---

## 常见问题

<details>
<summary>1. 和始祖库 Pi 是什么关系？</summary>

Pi for Android 是基于官方始祖项目 **[`earendil-works/pi`](https://github.com/earendil-works/pi)**（源自 **[`badlogic/pi-mono`](https://github.com/badlogic/pi-mono)**，核心包 `@earendil-works/pi-coding-agent` 1.11.0）构建的第三方原生 Android 前端。它没有在 Kotlin 里另写一套 Agent 循环，而是通过薄薄一层 Node.js `sdk-host` 直接调用官方 SDK，从而保证与上游功能、扩展和 `~/.pi` 配置完全一致。

</details>

<details>
<summary>2. Ubuntu 和内置 Termux 双系统会互相覆盖文件吗？</summary>

不会。两套系统在根目录、包管理器（`apt`/glibc vs `pkg`/Bionic）及用户目录（`~/.pi/agent` 与 `~/projects`）上完全隔离，但共享 `/sdcard` 与内置多标签 PTY 终端。

</details>

<details>
<summary>3. 为什么不内置网络搜索或子代理？</summary>

遵循 Pi 始祖库的极简理念：不内置强绑定工作流挤占上下文 Token。需要任何能力时，直接安装上游扩展、技能或 MCP，或直接在聊天里让 AI 帮你装、帮你写。

</details>

<details>
<summary>4. Ubuntu 的四种引擎（TAWCROOT / PRoot / Proroot / Chroot）怎么选？</summary>

**TAWCROOT (v8)**（开源单进程 seccomp，CI 源码编译）开销更低、多线程 Node.js 更稳；**PRoot** 兼容性最广；**Proroot** 为可选低开销方案；已 Root 设备可使用 **Chroot (Root)** 获得接近原生性能（切换时自动清理挂载）。详见 [docs/runtime-engines.md](docs/runtime-engines.md)。

</details>

<details>
<summary>5. 数据存在哪里？为什么不上 Google Play？</summary>

会话历史（JSONL）、设置与凭据均仅保存在手机本机，无遥测与广告 SDK。主力 `sideload28` 版本为了在 Android 10+ 执行本地 Linux 二进制而固定 `targetSdk = 28`，与 Google Play 目标 API 政策冲突；两个变体均使用固定侧载签名以便无缝原地升级。

</details>

---

## 更多内置与可选能力

在核心编码、双系统 Linux 与 Pi 生态之外，应用也附带了以下辅助能力（所有设备端扩展**默认全部关闭，0 Token 占用**）：

<picture><source media="(prefers-color-scheme: dark)" srcset="docs/assets/scene-themes-reading-zh-dark.webp" /><source media="(prefers-color-scheme: light)" srcset="docs/assets/scene-themes-reading-zh-light.webp" /><img src="docs/assets/scene-themes-reading-zh-light.webp" alt="OKLab 感知主题工坊与离线 Markdown、MathJax 4、Mermaid 12 排版预览" width="100%" /></picture>

- **OKLab 主题工坊与离线富文本阅读**：内置 OKLab/OKHSL 59 项标准 Pi Theme Token 合成器（含 `Carbon`、`Warm Ink`、`Tokyo Night`、`Rosé Pine`、`Flexoki`、`Catppuccin`、`OLED` 等双模式预设），以及离线 Markdown、**MathJax 4**、**Mermaid 12**、**Copy Studio** 划选复制工作台与 Android 系统分享接收（`ACTION_SEND`）。
- **按需开启的本机设备扩展** *（位于「设置 → 设备能力」，默认全关，未开启时零启动开销、零提示词注入）*：
  - `web_browser`：双态硬件加速 Chromium Agent 浏览器——支持**静默后台**与**可拖动、可调大小的悬浮窗跟随**（一键无缝全屏/缩回、悬浮窗多标签切换、常驻「接管 / 交还 AI」控制、零重载不丢页面与登录态）；采用**紧凑 ARIA 编号树**（穿透深层 SPA、Shadow DOM 与同源 `<iframe>`，弹窗自动聚焦、支持 `query` 检索与抗编号漂移 `diff`），内置防遮挡/可用性检测（支持 `click`/`hover`/`check`/`uncheck` 与 `contenteditable` 富文本输入）、**无视悬浮窗大小的全视口 GPU WebGL 截屏**、Set-of-Mark 视觉标号、`request_user` 人工登录/验证码协作、桌面/移动视图切换、JS `eval` 与矢量 PDF，也可随时从对话页右上角 `⋯` 打开使用。
  - `android_shizuku`：接入官方 Shizuku AIDL `UserService`，按需执行 ADB / Root Shell 命令。
  - `media_library` & `studio`：可选的相册素材检索、Media3 硬件音视频管线、HyperFrames OES 渲染与 `pimedia` CLI（仅在开启对应能力时自动联动挂载内置媒体技能）。

---

## 数据、权限与安全边界

- **零遥测**：无任何统计与广告 SDK，网络请求仅发往你配置的模型接口、MCP 服务器、软件包镜像与手动更新检查。
- **路径安全与回环隔离**：会话导出与库命令内置符号链接路径越界防护；可选设备扩展仅通过 `127.0.0.1` + 每会话 256-bit Bearer Token 通信，并写入预写式 JSONL 审计日志。
- **权限说明**：`INTERNET`（模型接口）、前台服务 + 唤醒锁 + 通知（后台回合保活）、`MANAGE_EXTERNAL_STORAGE`（仅主动选择外部文件夹作工作区时申请）；相册与 Shizuku 权限仅在主动启用对应扩展时请求。

---

## 给开发者

<details>
<summary>展开架构图、技术文档、CI 门禁与源码构建命令</summary>

### 架构概览

```mermaid
flowchart TB
    A["Android 原生界面（Kotlin · Jetpack Compose · Navigation 3）"]
    B["移动虚拟 TUI · 多标签 PTY 终端 · 原生预览器 · 离线 Markdown/MathJax/Mermaid"]
    C["强类型 JSONL 帧协议（seq · epoch · backpressure）"]
    D["Node.js SDK 宿主（host.bundle.mjs + builtin:pi-android-bridge）"]
    E["官方 @earendil-works/pi-coding-agent 1.11.0 SDK"]
    F1["系统 1：Ubuntu 24.04 ARM64 / Node 24\n(TAWCROOT v8 · PRoot · Proroot · Root Chroot)"]
    F2["系统 2：内置原生 Bionic Termux\n零容器开销 · 16 字节 ELF 重定位"]

    A --> B --> C <--> D --> E
    D --> F1
    D --> F2
```

- **技术文档**：[架构设计](docs/sdk-host/architecture.md) · [通信协议](docs/sdk-host/protocol.md) · [SDK 升级指南](docs/sdk-host/upgrading.md) · [运行时引擎说明](docs/runtime-engines.md) · [工程规范 AGENTS.md](AGENTS.md)
- **自动化门禁（每次推送 6 项 CI）**：`tawcroot` NDK 编译、`SDK Host` 契约与 394 项运行态校验（含冷启动 `import-audit`）、`Static safety guards`（冷启动与双语守卫）、`JVM unit tests`、`APK modern36`、`APK sideload28`。

### 从源码构建

```bash
git clone https://github.com/heikeyangle-code/pi-android.git
cd pi-android

# 1. 运行 SDK 宿主契约、运行态测试、冷启动守卫与单测
node tools/sdk-host/contract.mjs
node tools/sdk-host/test.mjs
node tools/check-startup-perf.mjs
./gradlew :protocol:test :app:testDebugUnitTest

# 2. 拉取运行时分包并编译 Release APK
node tools/fetch-runtime.mjs
./gradlew :app:assembleSideload28Release
# 或 ./gradlew :app:assembleModern36Release
```

</details>

## 许可证与致谢

本项目采用 [MIT 许可证](LICENSE) 开源。安装包内随附的第三方组件按各自上游许可证分发，详见应用内 **设置 → 开源许可** 或 [app/src/main/assets/licenses/](app/src/main/assets/licenses/)。

- **始祖项目**：**[earendil-works/pi](https://github.com/earendil-works/pi)**（源自 **[badlogic/pi-mono](https://github.com/badlogic/pi-mono)**）/ **`@earendil-works/pi-coding-agent`** —— 核心 Agent 运行时、工具、扩展与 MCP 能力。
- **[Termux](https://github.com/termux)**（`terminal-emulator`、`terminal-view`、`proot` 与原生 Bionic 生态）、**[wmww/tawc](https://github.com/wmww/tawc)**（`tawcroot`）与 **[proroot](https://github.com/coderredlab/proroot)**。
- **[AndroidX Navigation 3](https://developer.android.com/guide/navigation)**、**[Jetpack Media3](https://developer.android.com/media/media3)**、**[AndroidX WebKit](https://developer.android.com/jetpack/androidx/releases/webkit)**、**[Shizuku API](https://github.com/RikkaApps/Shizuku-API)**、**[Mermaid](https://github.com/mermaid-js/mermaid)**、**[MathJax](https://github.com/mathjax/MathJax)** 与随包字体（IBM Plex Sans SC、JetBrains Mono、Geist Mono、Source Han Serif CN、LXGW WenKai）。
