/**
 * pimedia — Zero-dependency dual-system (PRoot Ubuntu + native Termux) CLI
 * for Pi Android native MediaStore, 3-Tier Media3 Hardware + HyperFrames Studio,
 * 100% offline 456-item HyperFrames registry (catalog-index.json + registry-bundle.json.br),
 * 3 official CSS themes, and 19 bundled offline SFX MP3s.
 */
import { existsSync, realpathSync, statSync } from "node:fs";
import { copyFile, mkdir, readdir, readFile, writeFile } from "node:fs/promises";
import { homedir } from "node:os";
import { basename, dirname, isAbsolute, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { brotliDecompressSync } from "node:zlib";

export const BOOLEAN_FLAGS = new Set([
	"favorite",
	"favoriteOnly",
	"exact",
	"save",
	"overwrite",
	"force",
	"flat",
	"no-overwrite",
	"sheet",
	"strip",
	"stripAll",
	"in-place",
	"inPlace",
	"no-beats",
	"beat-aligned",
	"beatAligned",
	"timeline",
	"summary",
	"full",
	"remote",
	"json",
	"landscape",
	"no-cache",
	"no-end",
	"help",
	"h",
]);

function isOptionToken(token) {
	if (!token || token === "-") return false;
	if (token.startsWith("--")) return true;
	// Treat `-o`, `-h` as short flags, NOT negative numbers like `-1` or `-2.5`.
	return /^-[a-zA-Z]/.test(token);
}

function parseBoolLiteral(val) {
	const s = String(val).trim().toLowerCase();
	if (s === "true" || s === "1" || s === "yes") return true;
	if (s === "false" || s === "0" || s === "no") return false;
	return Boolean(val);
}

export function parseFlags(argv) {
	const pos = [];
	const flags = {};
	for (let i = 0; i < argv.length; i++) {
		const a = argv[i];
		if (a === "--") {
			pos.push(...argv.slice(i + 1));
			break;
		}
		if (a.startsWith("--") && a.length > 2) {
			const eq = a.indexOf("=");
			if (eq > 0) {
				const key = a.slice(2, eq);
				const val = a.slice(eq + 1);
				flags[key] = BOOLEAN_FLAGS.has(key) ? parseBoolLiteral(val) : val;
			} else {
				const key = a.slice(2);
				if (BOOLEAN_FLAGS.has(key)) {
					flags[key] = true;
				} else if (i + 1 < argv.length && !isOptionToken(argv[i + 1])) {
					flags[key] = argv[++i];
				} else {
					flags[key] = true;
				}
			}
		} else if (a === "-o" && i + 1 < argv.length && !isOptionToken(argv[i + 1])) {
			flags.out = argv[++i];
		} else if (a === "-h") {
			flags.help = true;
		} else {
			pos.push(a);
		}
	}
	return { pos, flags };
}

/**
 * Parse a time/duration argument into non-negative integer milliseconds.
 * Supports: "1500ms", "1.5s", "2m", "1m30s", "01:02.5", or bare numbers.
 * - defaultUnit="auto" (for --at): bare numbers < 100 are treated as seconds; >= 100 as ms.
 * - defaultUnit="ms" (for --duration): bare numbers are treated as ms.
 */
export function parseDurationMs(raw, defaultUnit = "auto", flagName = "time") {
	if (raw === undefined || raw === null || raw === "") return undefined;
	if (typeof raw === "boolean") {
		throw new Error(`Invalid --${flagName} value: missing time argument`);
	}
	const str = String(raw).trim().toLowerCase();
	if (!str) return undefined;

	// mm:ss(.ms) or hh:mm:ss(.ms)
	if (/^\d+:\d+(?::\d+)?(?:\.\d+)?$/.test(str)) {
		const parts = str.split(":").map(Number);
		if (parts.some((n) => !Number.isFinite(n) || n < 0)) {
			throw new Error(`Invalid --${flagName} value: ${raw}`);
		}
		const seconds = parts.length === 3 ? parts[0] * 3600 + parts[1] * 60 + parts[2] : parts[0] * 60 + parts[1];
		return Math.round(seconds * 1000);
	}

	// Compound e.g. "1m30s" or "1m30.5s"
	const compound = /^(\d+(?:\.\d+)?)m(\d+(?:\.\d+)?)s$/.exec(str);
	if (compound) {
		const mins = Number(compound[1]);
		const secs = Number(compound[2]);
		return Math.round((mins * 60 + secs) * 1000);
	}

	// Explicit unit suffix: ms, s, m
	const unitMatch = /^(-?\d+(?:\.\d+)?)(ms|s|m)$/.exec(str);
	if (unitMatch) {
		const num = Number(unitMatch[1]);
		const unit = unitMatch[2];
		if (!Number.isFinite(num) || num < 0) {
			throw new Error(`Invalid --${flagName} value (must be >= 0): ${raw}`);
		}
		if (unit === "ms") return Math.round(num);
		if (unit === "s") return Math.round(num * 1000);
		return Math.round(num * 60_000);
	}

	// Bare number
	if (/^-?\d+(?:\.\d+)?$/.test(str)) {
		const num = Number(str);
		if (!Number.isFinite(num) || num < 0) {
			throw new Error(`Invalid --${flagName} value (must be >= 0): ${raw}`);
		}
		if (defaultUnit === "ms") return Math.round(num);
		if (defaultUnit === "s") return Math.round(num * 1000);
		// auto: < 100 (or decimal) is seconds, >= 100 integer is milliseconds
		if (num > 0 && (num < 100 || str.includes("."))) {
			return Math.round(num * 1000);
		}
		return Math.round(num);
	}

	throw new Error(`Invalid --${flagName} value: "${raw}" (expected e.g. 1500ms, 1.5s, 01:02.5, or number)`);
}

function parseNumberFlag(raw, flagName) {
	if (raw === undefined || raw === null) return undefined;
	if (typeof raw === "boolean") throw new Error(`Missing numeric value for --${flagName}`);
	const n = Number(raw);
	if (!Number.isFinite(n)) throw new Error(`Invalid numeric value for --${flagName}: ${raw}`);
	return n;
}

export function parseBridgeResponse(text, status, ok) {
	let data = {};
	if (text && text.trim().length > 0) {
		try {
			data = JSON.parse(text);
		} catch {
			const snippet = text.trim().replace(/\s+/g, " ").slice(0, 240);
			if (!ok) {
				throw new Error(`[${status}] Bridge returned non-JSON error: ${snippet}`);
			}
			throw new Error(`[${status}] Bridge returned invalid JSON: ${snippet}`);
		}
	}
	if (!ok || data.ok === false) {
		const msg = data.reason || data.error || `HTTP ${status}`;
		throw new Error(data.hint ? `[${data.code || status}] ${msg}\nHint: ${data.hint}` : `[${data.code || status}] ${msg}`);
	}
	return data;
}

async function loadBridgeConfig() {
	const candidates = [
		process.env.PI_ANDROID_BRIDGE_FILE,
		process.env.PI_CODING_AGENT_DIR ? join(process.env.PI_CODING_AGENT_DIR, "device-bridge.json") : null,
		join(homedir(), ".pi", "agent", "device-bridge.json"),
		join(homedir(), ".pi", "device-bridge.json"),
		"/root/.pi/device-bridge.json",
		"/root/.pi/agent/device-bridge.json",
	].filter(Boolean);

	for (const p of candidates) {
		try {
			const parsed = JSON.parse(await readFile(p, "utf8"));
			if (typeof parsed.port === "number" && typeof parsed.token === "string") return parsed;
		} catch {
			// next candidate
		}
	}
	throw new Error("device-bridge.json not found. Ensure Pi Android bridge is running.");
}

async function call(endpoint, body = {}) {
	const cfg = await loadBridgeConfig();
	const payload = body && typeof body === "object" && !("cwd" in body) ? { ...body, cwd: process.cwd() } : body;
	const res = await fetch(`http://127.0.0.1:${cfg.port}${endpoint}`, {
		method: "POST",
		headers: {
			"Content-Type": "application/json",
			Authorization: `Bearer ${cfg.token}`,
		},
		body: JSON.stringify(payload),
	});
	const text = await res.text();
	return parseBridgeResponse(text, res.status, res.ok);
}

async function waitJob(jobId) {
	let lastPct = -1;
	let cancelling = false;
	const onSignal = (sig) => {
		if (cancelling) return;
		cancelling = true;
		process.stderr.write(`[pimedia] Received ${sig}, cancelling job ${jobId}...\n`);
		call("/app/jobs/cancel", { jobId })
			.catch(() => {})
			.finally(() => {
				process.exit(sig === "SIGINT" ? 130 : 143);
			});
	};
	process.on("SIGINT", onSignal);
	process.on("SIGTERM", onSignal);
	try {
		while (true) {
			const st = await call("/app/jobs/status", { jobId });
			if (st.progress !== lastPct) {
				lastPct = st.progress;
				process.stderr.write(`[pimedia] ${st.stage}: ${st.progress}%\n`);
			}
			if (st.status === "completed") return st.output || st;
			if (st.status === "failed") throw new Error(st.error || `Job ${jobId} failed`);
			if (st.status === "cancelled") throw new Error(`Job ${jobId} cancelled`);
			await new Promise((r) => setTimeout(r, 250));
		}
	} finally {
		process.off("SIGINT", onSignal);
		process.off("SIGTERM", onSignal);
	}
}

async function findSkillAsset(relPath) {
	const cfg = await loadBridgeConfig().catch(() => null);
	const skillDirs = [];
	if (process.env.PIMEDIA_SKILLS_DIR) {
		skillDirs.push(process.env.PIMEDIA_SKILLS_DIR);
	}
	if (typeof cfg?.skillsDir === "string" && cfg.skillsDir.length > 0) {
		skillDirs.push(cfg.skillsDir);
	}
	if (Array.isArray(cfg?.skillPaths)) {
		for (const p of cfg.skillPaths) {
			if (typeof p !== "string") continue;
			skillDirs.push(p.endsWith("/SKILL.md") ? dirname(dirname(p)) : p);
		}
	}
	// Co-located immutable media store: /opt/pi/media/pimedia.mjs -> /opt/pi/media/skills
	const scriptDir = dirname(fileURLToPath(import.meta.url));
	skillDirs.push(join(scriptDir, "skills"));
	skillDirs.push("/opt/pi/media/skills");
	const candidates = skillDirs.map((d) => join(d, relPath));
	for (const p of candidates) {
		if (existsSync(p)) return p;
	}
	return null;
}

async function loadCatalogItems() {
	const regPath = await findSkillAsset(join("hyperframes", "registry.json"));
	const catPath = await findSkillAsset(join("hyperframes", "catalog-index.json"));
	const reg = regPath ? JSON.parse(await readFile(regPath, "utf8")) : { items: [] };
	const cat = catPath ? JSON.parse(await readFile(catPath, "utf8")) : [];
	const catMap = new Map();
	if (Array.isArray(cat)) {
		for (const entry of cat) {
			if (entry && entry.name) catMap.set(entry.name, entry);
		}
	}
	const merged = [];
	const seen = new Set();
	for (const it of Array.isArray(reg.items) ? reg.items : []) {
		if (!it?.name) continue;
		seen.add(it.name);
		const rich = catMap.get(it.name);
		merged.push({
			name: it.name,
			type: rich?.type || String(it.type || "component").replace(/^hyperframes:/, ""),
			rawType: it.type || "hyperframes:component",
			title: rich?.title || it.name,
			description: rich?.description || "",
			tags: Array.isArray(rich?.tags) ? rich.tags : [],
		});
	}
	for (const entry of Array.isArray(cat) ? cat : []) {
		if (!entry?.name || seen.has(entry.name)) continue;
		merged.push({
			name: entry.name,
			type: entry.type || "component",
			rawType: `hyperframes:${entry.type || "component"}`,
			title: entry.title || entry.name,
			description: entry.description || "",
			tags: Array.isArray(entry.tags) ? entry.tags : [],
		});
	}
	if (merged.length === 0) {
		throw new Error("Bundled hyperframes catalog/registry index not found.");
	}
	return merged;
}

async function loadOfflineRegistryBundle() {
	const p = await findSkillAsset(join("hyperframes", "registry-bundle.json.br"));
	if (!p) return null;
	const compressed = await readFile(p);
	const raw = brotliDecompressSync(compressed).toString("utf8");
	return JSON.parse(raw);
}

function registryFolderForType(type) {
	if (String(type).includes("example")) return "examples";
	if (String(type).includes("block")) return "blocks";
	return "components";
}

function scoreCatalogHit(item, tokens) {
	if (tokens.length === 0) return 1;
	const nameL = item.name.toLowerCase();
	const titleL = (item.title || "").toLowerCase();
	const tagsL = (item.tags || []).join(" ").toLowerCase();
	const descL = (item.description || "").toLowerCase();
	let score = 0;
	for (const tk of tokens) {
		let matched = false;
		if (nameL === tk) {
			score += 20;
			matched = true;
		} else if (nameL.includes(tk)) {
			score += 10;
			matched = true;
		}
		if (tagsL.includes(tk)) {
			score += 8;
			matched = true;
		}
		if (titleL.includes(tk)) {
			score += 6;
			matched = true;
		}
		if (descL.includes(tk)) {
			score += 3;
			matched = true;
		}
		if (!matched) return 0;
	}
	return score;
}

export function resolveMaybeLocal(raw) {
	if (!raw) return raw;
	let s = String(raw).trim();
	if (s.startsWith("@")) s = s.slice(1).trim();
	if (/^(content|https?|file):\/\//i.test(s)) return s;
	if (s === "~") return homedir();
	if (s.startsWith("~/")) return resolve(join(homedir(), s.slice(2)));
	return resolve(s);
}

function requireSource(pos, usage) {
	if (!pos[0]) throw new Error(`Missing required source argument.\nUsage: ${usage}`);
	return resolveMaybeLocal(pos[0]);
}

export function parseHtmlTimeline(html) {
	const rootMatch = html.match(/<[^>]*data-composition-id=["']([^"']+)["'][^>]*>/i);
	const attr = (tag, name) => {
		const m = tag.match(new RegExp(`${name}=["']([^"']+)["']`, "i"));
		return m ? m[1] : null;
	};
	const parseSec = (raw, fallback = 0) => {
		if (raw === null || raw === undefined || raw === "") return fallback;
		const s = String(raw).trim().toLowerCase();
		if (s.endsWith("ms")) {
			const v = Number(s.slice(0, -2));
			return Number.isFinite(v) ? v / 1000 : fallback;
		}
		if (s.endsWith("s")) {
			const v = Number(s.slice(0, -1));
			return Number.isFinite(v) ? v : fallback;
		}
		const v = Number(s);
		return Number.isFinite(v) ? v : fallback;
	};
	const rootTag = rootMatch ? rootMatch[0] : "";
	const clips = [];
	const clipRe = /<([a-zA-Z0-9-]+)\b([^>]*\b(?:data-start|data-scene-id|data-clip-id|class=["'][^"']*\bclip\b)[^>]*)>/gi;
	let cm;
	while ((cm = clipRe.exec(html)) !== null) {
		const full = cm[0];
		if (/data-composition-id=/i.test(full)) continue;
		const startRaw = attr(full, "data-start") !== null ? attr(full, "data-start") : "0";
		const durRaw = attr(full, "data-duration");
		const absStart = parseSec(startRaw, 0);
		const durSec = durRaw !== null ? parseSec(durRaw, null) : null;
		clips.push({
			tag: cm[1].toLowerCase(),
			id: attr(full, "id") || attr(full, "data-scene-id") || attr(full, "data-clip-id"),
			src: attr(full, "src"),
			start: startRaw,
			duration: durRaw,
			absStart,
			absEnd: durSec !== null ? Number((absStart + durSec).toFixed(3)) : null,
		});
	}
	return {
		compositionId: attr(rootTag, "data-composition-id") || "root",
		width: Number(attr(rootTag, "data-width") || 1080),
		height: Number(attr(rootTag, "data-height") || 1920),
		fps: Number(attr(rootTag, "data-fps") || 30),
		duration: attr(rootTag, "data-duration") || "3s",
		clips,
	};
}

export const DOC_TOPICS = {
	format: "hyperframes/references/format.md",
	compositions: "hyperframes/references/format.md",
	"data-attributes": "hyperframes/references/format.md",
	runtimes: "hyperframes/references/runtimes.md",
	gsap: "hyperframes/references/runtimes.md",
	motion: "hyperframes/references/motion.md",
	look: "hyperframes/references/look.md",
	film: "hyperframes/references/film.md",
	captions: "hyperframes/references/captions.md",
	overlays: "hyperframes/references/overlays.md",
	sound: "hyperframes/references/sound.md",
	story: "hyperframes/references/story.md",
	spec: "hyperframes/references/spec.md",
	storyboard: "hyperframes/references/storyboard.md",
	"storyboard-format": "hyperframes/references/storyboard-format.md",
	review: "hyperframes/references/review.md",
	troubleshooting: "hyperframes/references/review.md",
	"path-tracing": "hyperframes/references/path-tracing.md",
	themes: "hyperframes/themes/CONTRACT.md",
	sfx: "media-audio-sfx/audio/references/sfx.md",
	bgm: "media-audio-sfx/audio/references/bgm.md",
	audio: "media-audio-sfx/references/audio.md",
	mixing: "media-audio-sfx/references/mixing.md",
	grading: "media-audio-sfx/references/grading.md",
	discovery: "hyperframes-registry/references/discovery.md",
	search: "hyperframes-registry/references/search.md",
	"wiring-blocks": "hyperframes-registry/references/wiring-blocks.md",
	"wiring-components": "hyperframes-registry/references/wiring-components.md",
	"reverse-start": "reverse-any-video/references/start.md",
	"reverse-match": "reverse-any-video/references/match.md",
};

export function buildScaffoldHtml({ title = "Pi Studio Composition", width = 1080, height = 1920, fps = 30, duration = "5s", themeCss = null } = {}) {
	const safeTitle = String(title).replace(/[&<>"]/g, (ch) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;" })[ch]);
	const themeLink = themeCss ? `  <link rel="stylesheet" href="./${themeCss}" />\n` : "";
	return `<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8" />
  <title>${safeTitle}</title>
${themeLink}  <style>
    * { box-sizing: border-box; margin: 0; padding: 0; }
    html, body { width: ${width}px; height: ${height}px; overflow: hidden; background: #0b0d12; color: #f5f7fb; font-family: system-ui, -apple-system, sans-serif; }
    .stage { position: relative; width: 100%; height: 100%; display: flex; align-items: center; justify-content: center; flex-direction: column; gap: 20px; padding: 64px; text-align: center; }
    .badge { font-size: 24px; letter-spacing: 0.16em; text-transform: uppercase; color: #7dd3fc; opacity: 0; animation: fadeUp 0.6s ease-out 0.15s forwards; }
    .headline { font-size: 84px; font-weight: 800; line-height: 1.08; opacity: 0; animation: fadeUp 0.7s ease-out 0.35s forwards; }
    @keyframes fadeUp {
      from { opacity: 0; transform: translateY(28px); }
      to { opacity: 1; transform: translateY(0); }
    }
  </style>
</head>
<body>
  <div data-composition-id="root" data-width="${width}" data-height="${height}" data-fps="${fps}" data-duration="${duration}" data-bg="#0b0d12" class="stage">
    <div class="badge">HyperFrames · Pi Studio</div>
    <h1 class="headline" data-var-text="title">${safeTitle}</h1>
  </div>
</body>
</html>
`;
}

function compactObject(obj) {
	const out = {};
	for (const [k, v] of Object.entries(obj)) {
		if (v !== undefined) out[k] = v;
	}
	return out;
}

/**
 * Build the request body for `/app/studio/{check,still,preview,render,pdf}`.
 * - Directories set ONLY `projectDir`; HTML files set ONLY `htmlPath`.
 * - `.json` specs are loaded first, with relative `htmlPath`/`projectDir` resolved relative to the spec file,
 *   and explicit CLI flags always override values from the JSON spec.
 */
export async function buildStudioBody(target, flags, readFileFn = readFile) {
	if (!target) {
		throw new Error("Missing target HTML file, project directory, or timeline spec JSON.\nRun 'pimedia studio --help' for usage.");
	}
	const resolvedTarget = resolveMaybeLocal(target);
	const isJson = /\.json$/i.test(resolvedTarget);
	const isHtmlExt = /\.html?$/i.test(resolvedTarget);

	let baseSpec = {};
	if (isJson) {
		const rawSpec = await readFileFn(resolvedTarget, "utf8");
		let parsed;
		try {
			parsed = JSON.parse(rawSpec);
		} catch (e) {
			throw new Error(`Invalid JSON spec in ${resolvedTarget}: ${e.message}`);
		}
		if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
			throw new Error(`Timeline spec JSON must be a JSON object: ${resolvedTarget}`);
		}
		baseSpec = { ...parsed };
		const specDir = dirname(resolvedTarget);
		if (typeof baseSpec.htmlPath === "string" && baseSpec.htmlPath && !isAbsolute(baseSpec.htmlPath) && !/^(content|https?|file):\/\//i.test(baseSpec.htmlPath)) {
			baseSpec.htmlPath = resolve(specDir, baseSpec.htmlPath);
		}
		if (typeof baseSpec.projectDir === "string" && baseSpec.projectDir && !isAbsolute(baseSpec.projectDir)) {
			baseSpec.projectDir = resolve(specDir, baseSpec.projectDir);
		}
	} else {
		let isDir = false;
		if (existsSync(resolvedTarget)) {
			try {
				isDir = statSync(resolvedTarget).isDirectory();
			} catch {
				isDir = false;
			}
		} else {
			isDir = !isHtmlExt;
		}
		if (isDir) {
			baseSpec.projectDir = resolvedTarget;
		} else {
			baseSpec.htmlPath = resolvedTarget;
		}
	}

	const codecNorm = flags.codec ? String(flags.codec).toLowerCase() : undefined;
	const videoMime =
		codecNorm === "hevc" || codecNorm === "h265"
			? "video/hevc"
			: codecNorm === "avc" || codecNorm === "h264"
				? "video/avc"
				: codecNorm === "av1" || codecNorm === "av01"
					? "video/av01"
					: codecNorm === "vp9"
						? "video/x-vnd.on2.vp9"
						: codecNorm === "vp8"
							? "video/x-vnd.on2.vp8"
							: codecNorm
								? (() => {
										throw new Error(`Unsupported --codec "${flags.codec}". Use h264, h265, av1, vp8, or vp9.`);
									})()
								: undefined;

	let parsedVars;
	if (flags.vars !== undefined) {
		try {
			const v = JSON.parse(String(flags.vars));
			if (!v || typeof v !== "object" || Array.isArray(v)) {
				throw new Error("expected JSON object");
			}
			parsedVars = v;
		} catch (e) {
			throw new Error(`Invalid --vars JSON: ${e.message}`);
		}
	}

	const rawTargetSize = flags["target-size-mb"] ?? flags["target-size"] ?? flags.targetSizeMb;
	const rawAt = flags.at ?? flags.time ?? flags["time-ms"] ?? flags.timeMs;
	const singleTimeMs =
		rawAt !== undefined && !String(rawAt).includes(",")
			? parseDurationMs(rawAt, "auto", "at")
			: undefined;

	const cliOverrides = compactObject({
		width: parseNumberFlag(flags.width, "width"),
		height: parseNumberFlag(flags.height, "height"),
		fps: parseNumberFlag(flags.fps, "fps"),
		durationMs: parseDurationMs(flags.duration, "ms", "duration"),
		timeMs: singleTimeMs,
		outputPath: flags.out ? resolve(String(flags.out)) : undefined,
		videoMime,
		container: flags.container !== undefined ? String(flags.container) : undefined,
		bitrate: parseNumberFlag(flags.bitrate, "bitrate"),
		targetSizeMb: parseNumberFlag(rawTargetSize, "target-size-mb"),
		quality: flags.quality !== undefined ? String(flags.quality) : undefined,
		format: flags.format !== undefined ? String(flags.format) : undefined,
		variables: parsedVars,
		verifyFrames: parseNumberFlag(flags.verify, "verify"),
		saveToGallery: flags.save !== undefined ? Boolean(flags.save) : undefined,
		overwrite: flags["no-overwrite"] ? false : flags.overwrite !== undefined ? Boolean(flags.overwrite) : undefined,
		album: flags.album !== undefined ? String(flags.album) : undefined,
		hdrMode: flags["hdr-mode"] !== undefined ? String(flags["hdr-mode"]) : undefined,
		iFrameIntervalSec: parseNumberFlag(flags["iframe-interval"], "iframe-interval"),
		maxBFrames: parseNumberFlag(flags["max-bframes"], "max-bframes"),
		portraitEncoding: flags["portrait-encoding"] !== undefined ? Boolean(flags["portrait-encoding"]) : undefined,
		retainUltraHdr: flags["retain-ultra-hdr"] !== undefined ? Boolean(flags["retain-ultra-hdr"]) : undefined,
		resumeFromPath: flags["resume-from"] ? resolve(String(flags["resume-from"])) : undefined,
		enableUltraHdr: flags["ultra-hdr"] !== undefined ? Boolean(flags["ultra-hdr"]) : undefined,
		landscape: flags.landscape !== undefined ? Boolean(flags.landscape) : undefined,
		paperSize: flags.paper !== undefined ? String(flags.paper) : undefined,
		useCache: flags["no-cache"] ? false : undefined,
	});

	return { ...baseSpec, ...cliOverrides };
}

const HELP_MAP = {
	media: [
		"pimedia media <subcommand> [source] [flags]",
		"  browse [--type all|visual|image|video|audio] [--query q] [--album a] [--favorite] [--volume name] [--limit 16] [--cols 4] [--width 240] [--out file]",
		"  list|find [--type all|visual|image|video|audio] [--query q] [--album a] [--favorite] [--after sec] [--before sec] [--since-generation n] [--volume name] [--limit 40]",
		"  stats [--volume name]",
		"  albums [--type all|image|video|audio] [--volume name]",
		"  thumbnail <source...> [--width 320] [--out dir]",
		"  probe|inspect <source...>",
		"  analyze <source> [--include inspect,strip,scene_cuts,audio] [--buckets 12] [--width 240] [--out file]",
		"  frames <source> [--times 0,1000,2000] [--interval 1000] [--exact] [--width 720] [--out dir]",
		"  strip <source> [--buckets 12] [--beat-aligned] [--exact] [--cols 4] [--width 240] [--out file]",
		"  contact-sheet <source...> [--cols 4] [--rows 3] [--frames-per-source 6] [--width 320] [--out file]",
		"  scene-cuts <source> [--sheet] [--out file]",
		"  scan <source> [--step 100|0] [--max-samples 180]   (0 or everyFrame scans every frame)",
		"  analyze-audio <source...> [--no-beats] [--timeline] [--max-timeline-points 120] [--full] [--speech-mode auto|energy]",
		"  exif <source> [--strip] [--in-place] [--out file]   (omit --strip to read EXIF)",
		"  import <uri> [--out path]",
		"  save <file> [--name filename] [--album name] [--no-overwrite]",
	].join("\n"),
	render: [
		"pimedia render <project|html|spec.json> [flags]",
		"  pimedia render <project|html|spec.json> --out out.mp4 [--width W] [--height H] [--fps 30] [--duration 5s|5000ms] [--codec h264|h265] [--target-size-mb 2] [--vars '{...}'] [--verify 3] [--save] [--no-cache]",
		"  pimedia render still <project|html|spec.json> --at 1.5s[,3.0s] --out frame.png|outDir",
		"  pimedia render pdf <project|html> --out doc.pdf [--landscape] [--paper A4]",
		"  pimedia render check <project|html|spec.json>",
		"  pimedia render preview <project|html|spec.json> [--out out.mp4]",
		"  pimedia render cache-clear",
	].join("\n"),
	studio: [
		"pimedia studio <check|still|preview|render|pdf|cache-clear> <project|html|spec.json> [flags]",
		"  check       Validate HTML or timeline spec and inspect selected tier (tier0_passthrough / tier1_media3_hardware / tier2_hyperframes_oes)",
		"  still       Render one or multiple frames (--at <1.5s|0.5s,1.5s,3.0s> --out frame.png|dir)",
		"  preview     Fast 720p hardware MP4 preview",
		"  render      Full hardware render (--out out.mp4 --codec h264|h265 --target-size-mb 2 --verify 3 --save --no-cache)",
		"  pdf         Export HTML document to paginated PDF (--out doc.pdf --landscape --paper A4)",
		"  cache-clear Clear Studio segment cache",
	].join("\n"),
	init: "pimedia init [dir] [--width 1080] [--height 1920] [--fps 30] [--duration 5s] [--theme bold|editorial|neutral] [--title '...']",
	docs: "pimedia docs [list | format | runtimes | motion | look | film | captions | sound | storyboard | review | sfx | bgm | mixing | discovery | wiring-blocks | wiring-components]",
	check: "pimedia check <project|html|spec.json> [--width W] [--height H] [--fps 30] [--duration 5s]",
	still: "pimedia still <project|html|spec.json> [--at 1.5s|0.5s,1.5s,3s] [--out frame.png|outDir] [--format png|jpg|webp] [--quality 92]",
	snapshot: "pimedia snapshot <project|html|spec.json> [--at 1.5s|0.5s,1.5s,3s] [--out frame.png|outDir]",
	preview: "pimedia preview <project|html|spec.json> [--out preview.mp4] [--duration 5s]",
	pdf: "pimedia pdf <project|html> [--out doc.pdf] [--landscape] [--paper A4|Letter]",
	"cache-clear": "pimedia cache-clear   Clear Studio segment cache",
	timeline: "pimedia timeline <projectDir|index.html>   Inspect composition dimensions, fps, duration, and clips",
	info: "pimedia info <projectDir|index.html>   Alias for 'pimedia timeline'",
	registry: "pimedia catalog [--query q] [--tag t] [--type component|block|example] [--limit 30]\npimedia add <name> [destDir] [--vars '{...}'] [--remote]",
	catalog: "pimedia catalog [--query q] [--tag t] [--type component|block|example] [--limit 30]",
	add: "pimedia add <name> [destDir] [--vars '{...}'] [--remote]",
	sfx: "pimedia sfx [list | path <name> | <query>]",
	shaders: "pimedia shaders [list | path]   List the 13 bundled upstream WebGL shader transitions and offline runtime script path",
	theme: "pimedia themes | pimedia theme <bold|editorial|neutral> [destDir]",
	themes: "pimedia themes | pimedia theme <bold|editorial|neutral> [destDir]",
	health: "pimedia health   Check Pi Android device bridge health",
};

export async function main(rawArgs = process.argv.slice(2)) {
	let [group, sub, ...rest] = rawArgs;
	if (!group || group === "-h" || group === "--help") {
		console.log(
			[
				"pimedia — Pi Android Native Media, 3-Tier Media3/HyperFrames Studio & Offline Registry CLI",
				"  pimedia health",
				"  pimedia init [dir] [--width 1080] [--height 1920] [--fps 30] [--duration 5s] [--theme bold|editorial|neutral]",
				"  pimedia docs [list | <topic>]                                        (offline HyperFrames & Media craft docs)",
				"  pimedia catalog [--query <q>] [--tag <tag>] [--type component|block|example] [--limit 30] [--json]",
				"  pimedia add <name> [destDir] [--vars '{...}'] [--remote] [--json]   (461 items 100% offline!)",
				"  pimedia themes | pimedia theme <bold|editorial|neutral> [destDir]",
				"  pimedia shaders [list | path]                                        (13 bundled WebGL GLSL transitions)",
				"  pimedia sfx [list | path <name> | <query>]                           (21 bundled offline MP3s)",
				"  pimedia check|still|preview|render|pdf|cache-clear <projectOrHtmlOrJson> [flags...]",
				"  pimedia media <browse|list|stats|albums|thumbnail|probe|analyze|frames|strip|contact-sheet|scene-cuts|scan|analyze-audio|exif|import|save> [args...]",
				"  pimedia timeline|info <projectOrHtml>",
			].join("\n"),
		);
		return;
	}

	if (rawArgs.slice(1).some((a) => a === "--help" || a === "-h")) {
		console.log(HELP_MAP[group] || `Usage: pimedia ${group} [args...] (run 'pimedia --help' for all commands)`);
		return;
	}

	if (group === "health") {
		console.log(JSON.stringify(await call("/app/health"), null, 2));
		return;
	}

	// Top-level convenience aliases
	if (group === "catalog") {
		rest = rawArgs.slice(1);
		group = "registry";
		sub = "search";
	} else if (group === "add") {
		rest = rawArgs.slice(1);
		group = "registry";
		sub = "add";
	} else if (group === "info") {
		group = "timeline";
	} else if (["check", "still", "preview", "pdf", "cache-clear", "cache_clear"].includes(group)) {
		sub = group;
		rest = rawArgs.slice(1);
		group = "studio";
	} else if (group === "render" && !["check", "still", "preview", "video", "render", "pdf", "cache-clear", "cache_clear"].includes(sub)) {
		rest = rawArgs.slice(1);
		group = "studio";
		sub = "render";
	} else if (group === "snapshot") {
		rest = rawArgs.slice(1);
		group = "studio";
		sub = "still";
	} else if (group === "init" || group === "docs") {
		rest = rawArgs.slice(1);
		sub = undefined;
	}

	const { pos, flags } = parseFlags(rest);

	if (group === "init") {
		const destDir = resolve(pos[0] || process.cwd());
		const width = flags.width !== undefined ? parseNumberFlag(flags.width, "width") : 1080;
		const height = flags.height !== undefined ? parseNumberFlag(flags.height, "height") : 1920;
		const fps = flags.fps !== undefined ? parseNumberFlag(flags.fps, "fps") : 30;
		const duration = flags.duration !== undefined ? String(flags.duration) : "5s";
		const title = flags.title !== undefined ? String(flags.title) : "Pi Studio Composition";
		await mkdir(destDir, { recursive: true });
		let themeCss = null;
		const filesWritten = [];
		if (flags.theme) {
			const cleanTheme = String(flags.theme).replace(/\.css$/, "");
			const themesDir = await findSkillAsset(join("hyperframes", "themes"));
			const srcTheme = themesDir ? join(themesDir, `${cleanTheme}.css`) : null;
			if (!srcTheme || !existsSync(srcTheme)) {
				throw new Error(`Theme not found: ${cleanTheme}. Available: bold, editorial, neutral`);
			}
			themeCss = `${cleanTheme}.css`;
			const themeOut = join(destDir, themeCss);
			await copyFile(srcTheme, themeOut);
			filesWritten.push(themeOut);
		}
		const indexPath = join(destDir, "index.html");
		const html = buildScaffoldHtml({ title, width, height, fps, duration, themeCss });
		await writeFile(indexPath, html, "utf8");
		filesWritten.unshift(indexPath);
		console.log(JSON.stringify({ ok: true, projectDir: destDir, entryHtml: indexPath, width, height, fps, duration, files: filesWritten }, null, 2));
		return;
	}

	if (group === "docs") {
		const topic = String(pos[0] || "list").trim().toLowerCase();
		if (topic === "list" || topic === "topics") {
			console.log(JSON.stringify({ topics: Object.keys(DOC_TOPICS).sort() }, null, 2));
			return;
		}
		const relPath = DOC_TOPICS[topic] || (topic.endsWith(".md") ? topic : null);
		if (!relPath) {
			throw new Error(`Unknown docs topic: "${topic}". Available: ${Object.keys(DOC_TOPICS).sort().join(", ")}`);
		}
		const found = await findSkillAsset(relPath);
		if (!found) {
			throw new Error(`Bundled doc not found for topic "${topic}" (${relPath}).`);
		}
		process.stdout.write(await readFile(found, "utf8"));
		return;
	}

	if (group === "themes" || group === "theme") {
		const themesDir = await findSkillAsset(join("hyperframes", "themes"));
		if (!themesDir) throw new Error("Bundled hyperframes themes directory not found.");
		const files = (await readdir(themesDir)).filter((f) => f.endsWith(".css")).sort();
		const targetName = group === "theme" ? (sub && !isOptionToken(sub) ? sub : pos[0]) : null;
		if (!targetName || targetName === "list") {
			console.log(
				JSON.stringify(
					{
						themesDir,
						themes: files.map((f) => ({ name: f.replace(/\.css$/, ""), path: join(themesDir, f) })),
					},
					null,
					2,
				),
			);
			return;
		}
		const cleanName = targetName.replace(/\.css$/, "");
		const srcFile = join(themesDir, `${cleanName}.css`);
		if (!existsSync(srcFile)) throw new Error(`Theme not found: ${cleanName}. Available: ${files.map((f) => f.replace(/\.css$/, "")).join(", ")}`);
		const destDir = resolve(pos[group === "theme" && sub && !isOptionToken(sub) ? 0 : 1] || process.cwd());
		await mkdir(destDir, { recursive: true });
		const outPath = join(destDir, `${cleanName}.css`);
		await copyFile(srcFile, outPath);
		console.log(JSON.stringify({ ok: true, theme: cleanName, path: outPath }, null, 2));
		return;
	}

	if (group === "sfx") {
		const manifestPath = await findSkillAsset(join("media-audio-sfx", "assets", "sfx", "manifest.json"));
		if (!manifestPath) throw new Error("Bundled SFX manifest.json not found.");
		const sfxDir = dirname(manifestPath);
		const manifest = JSON.parse(await readFile(manifestPath, "utf8"));
		const items = Array.isArray(manifest.items)
			? manifest.items
			: Object.entries(manifest).map(([k, v]) => ({ name: k, ...(typeof v === "object" ? v : { description: v }) }));
		if (sub === "path") {
			const name = String(pos[0] || "").replace(/\.mp3$/i, "");
			if (!name) throw new Error("Usage: pimedia sfx path <name>");
			const full = join(sfxDir, `${name}.mp3`);
			if (!existsSync(full)) throw new Error(`SFX not found: ${name}`);
			console.log(full);
			return;
		}
		const q = String(flags.query || pos[0] || (sub && sub !== "list" && !isOptionToken(sub) ? sub : "") || "").toLowerCase();
		const hits = q ? items.filter((it) => JSON.stringify(it).toLowerCase().includes(q)) : items;
		console.log(JSON.stringify({ sfxDir, count: hits.length, items: hits }, null, 2));
		return;
	}

	if (group === "shaders") {
		const scriptDir = dirname(fileURLToPath(import.meta.url));
		const runtimePath = join(scriptDir, "runtime", "shader-transitions.js");
		if (!existsSync(runtimePath)) throw new Error("Bundled shader-transitions.js runtime not found.");
		if (sub === "path") {
			console.log(runtimePath);
			return;
		}
		const lockPath = join(scriptDir, "upstream-lock.json");
		let shaders = [];
		let upstreamTag = null;
		if (existsSync(lockPath)) {
			try {
				const lock = JSON.parse(await readFile(lockPath, "utf8"));
				shaders = lock?.runtime?.shaderTransitions?.shaderNames || [];
				upstreamTag = lock?.releaseTag || null;
			} catch {
				shaders = [];
			}
		}
		console.log(
			JSON.stringify(
				{
					source: "bundled-offline",
					upstreamRelease: upstreamTag,
					webViewUrl: "/pi-runtime/shader-transitions.js",
					hostPath: runtimePath,
					globalName: "HyperFramesShaderTransitions",
					count: shaders.length,
					shaders,
				},
				null,
				2,
			),
		);
		return;
	}

	if (group === "timeline") {
		const rawTarget = sub && !isOptionToken(sub) ? sub : pos[0] || "index.html";
		const target = resolve(rawTarget);
		const htmlPath = existsSync(target) && statSync(target).isDirectory() ? join(target, "index.html") : /\.html?$/i.test(target) ? target : join(target, "index.html");
		const html = await readFile(htmlPath, "utf8");
		console.log(JSON.stringify(parseHtmlTimeline(html), null, 2));
		return;
	}

	if (group === "registry") {
		const items = await loadCatalogItems();
		if (sub === "search" || sub === "list") {
			const q = String(flags.query || pos[0] || "").toLowerCase().trim();
			const typeFilter = flags.type ? String(flags.type).toLowerCase() : "";
			const tagFilter = flags.tag ? String(flags.tag).toLowerCase() : "";
			const limit = flags.limit !== undefined ? parseNumberFlag(flags.limit, "limit") : 30;
			const tokens = q.split(/\s+/).filter(Boolean);
			const ranked = [];
			for (const it of items) {
				if (typeFilter && !it.type.toLowerCase().includes(typeFilter) && !it.rawType.toLowerCase().includes(typeFilter)) continue;
				if (tagFilter && !(it.tags || []).some((t) => String(t).toLowerCase().includes(tagFilter)) && !it.name.toLowerCase().includes(tagFilter)) continue;
				const score = scoreCatalogHit(it, tokens);
				if (score > 0) ranked.push({ score, item: it });
			}
			ranked.sort((a, b) => b.score - a.score || a.item.name.localeCompare(b.item.name));
			const hits = ranked.slice(0, limit).map((r) => ({
				name: r.item.name,
				type: r.item.type,
				title: r.item.title,
				description: r.item.description,
				tags: r.item.tags,
			}));
			console.log(JSON.stringify({ source: "bundled-offline", total: items.length, count: hits.length, items: hits }, null, 2));
			return;
		}
		if (sub === "add") {
			if (pos.length === 0) {
				throw new Error("Usage: pimedia add <name...> [destDir | --dir <dir>] [--flat] [--overwrite] [--vars '{...}'] [--remote]");
			}
			const itemMap = new Map(items.map((it) => [it.name, it]));
			const explicitDirFlag = flags.dir || flags.out || flags.dest || null;
			let names = [];
			let rawDestDir = explicitDirFlag ? String(explicitDirFlag) : null;
			if (!rawDestDir && pos.length >= 2 && !itemMap.has(pos[pos.length - 1])) {
				rawDestDir = pos[pos.length - 1];
				names = pos.slice(0, -1);
			} else {
				names = [...pos];
			}
			if (names.length === 0) {
				throw new Error("Usage: pimedia add <name...> [destDir | --dir <dir>] [--flat] [--overwrite] [--vars '{...}'] [--remote]");
			}
			const allowOverwrite = Boolean(flags.overwrite || flags.force);
			const flatMode = Boolean(flags.flat) && names.length === 1;
			const varsObj = flags.vars ? JSON.parse(String(flags.vars)) : null;
			const bundle = !flags.remote ? await loadOfflineRegistryBundle() : null;

			const installOne = async (name) => {
				const entry = itemMap.get(name);
				if (!entry) throw new Error(`Registry item not found: ${name}`);
				const folder = registryFolderForType(entry.rawType);
				const defaultSubdir = entry.type === "component" ? join("compositions", "components", name) : join("compositions", name);
				let destBase;
				if (!rawDestDir) {
					destBase = resolve(join(process.cwd(), defaultSubdir));
				} else {
					const resolvedParent = resolve(rawDestDir);
					// Isolate each template into `<destDir>/<name>/` unless `--flat` is requested
					// or `destDir` already ends with `<name>` — prevents installing multiple templates
					// into a shared directory (like `_refs`) from silently overwriting each other!
					destBase = flatMode || basename(resolvedParent) === name
						? resolvedParent
						: join(resolvedParent, name);
				}

				const pendingFiles = [];
				let sourceUsed = "bundled-offline";
				if (!flags.remote) {
					const bundledItem = bundle?.[name];
					if (bundledItem && bundledItem.files && Object.keys(bundledItem.files).length > 0) {
						for (const [relFile, rawContent] of Object.entries(bundledItem.files)) {
							let content = String(rawContent);
							if (varsObj && typeof varsObj === "object") {
								for (const [k, v] of Object.entries(varsObj)) {
									content = content.replaceAll(`{{${k}}}`, String(v));
								}
							}
							pendingFiles.push({ outPath: join(destBase, relFile), content });
						}
					}
				}

				if (pendingFiles.length === 0) {
					sourceUsed = "github-remote";
					const apiUrl = `https://api.github.com/repos/heygen-com/hyperframes/contents/registry/${folder}/${name}`;
					const res = await fetch(apiUrl, { headers: { "User-Agent": "pi-android-pimedia" } });
					if (!res.ok) throw new Error(`GitHub API ${res.status} fetching ${apiUrl}`);
					const files = await res.json();
					for (const f of Array.isArray(files) ? files : []) {
						if (f.type !== "file" || !f.download_url) continue;
						let content = await (await fetch(f.download_url, { headers: { "User-Agent": "pi-android-pimedia" } })).text();
						if (varsObj && typeof varsObj === "object") {
							for (const [k, v] of Object.entries(varsObj)) {
								content = content.replaceAll(`{{${k}}}`, String(v));
							}
						}
						pendingFiles.push({ outPath: join(destBase, f.name), content });
					}
				}

				if (!allowOverwrite) {
					const collisions = pendingFiles.filter((pf) => existsSync(pf.outPath)).map((pf) => pf.outPath);
					if (collisions.length > 0) {
						throw new Error(
							`Refusing to overwrite existing file(s) for "${name}" in ${destBase}: ${collisions.slice(0, 3).join(", ")}. Pass --overwrite to replace.`,
						);
					}
				}

				const written = [];
				for (const pf of pendingFiles) {
					await mkdir(dirname(pf.outPath), { recursive: true });
					await writeFile(pf.outPath, pf.content, "utf8");
					written.push(pf.outPath);
				}
				const entryHtml = written.find((p) => p.endsWith("/index.html")) || written.find((p) => /\.html?$/i.test(p)) || null;
				return { ok: true, source: sourceUsed, name, type: entry.type, destDir: destBase, entryHtml, fileCount: written.length, files: written };
			};

			if (names.length === 1) {
				console.log(JSON.stringify(await installOne(names[0]), null, 2));
			} else {
				const results = [];
				for (const n of names) results.push(await installOne(n));
				console.log(JSON.stringify({ ok: true, count: results.length, items: results }, null, 2));
			}
			return;
		}
	}

	if (group === "media") {
		if (sub === "find" || sub === "list") {
			const out = await call(
				"/app/media/list",
				compactObject({
					type: flags.type || "all",
					query: flags.query,
					album: flags.album,
					limit: flags.limit !== undefined ? parseNumberFlag(flags.limit, "limit") : 40,
					offset: flags.offset !== undefined ? parseNumberFlag(flags.offset, "offset") : 0,
					sortBy: flags.sortBy || flags["sort-by"],
					sortOrder: flags.sortOrder || flags["sort-order"],
					minDurationMs: parseDurationMs(flags["min-duration"], "ms", "min-duration"),
					maxDurationMs: parseDurationMs(flags["max-duration"], "ms", "max-duration"),
					minWidth: parseNumberFlag(flags["min-width"], "min-width"),
					afterSec: parseNumberFlag(flags.after ?? flags.afterSec, "after"),
					beforeSec: parseNumberFlag(flags.before ?? flags.beforeSec, "before"),
					favoriteOnly: Boolean(flags.favorite || flags.favoriteOnly),
					sinceGeneration: parseNumberFlag(flags["since-generation"] ?? flags.sinceGeneration, "since-generation"),
					volume: flags.volume,
				}),
			);
			console.log(JSON.stringify(out, null, 2));
			return;
		}
		if (sub === "browse") {
			const out = await call(
				"/app/media/browse",
				compactObject({
					type: flags.type || "all",
					query: flags.query,
					album: flags.album,
					limit: flags.limit !== undefined ? parseNumberFlag(flags.limit, "limit") : 16,
					offset: flags.offset !== undefined ? parseNumberFlag(flags.offset, "offset") : 0,
					sortBy: flags.sortBy || flags["sort-by"],
					sortOrder: flags.sortOrder || flags["sort-order"],
					minDurationMs: parseDurationMs(flags["min-duration"], "ms", "min-duration"),
					maxDurationMs: parseDurationMs(flags["max-duration"], "ms", "max-duration"),
					minWidth: parseNumberFlag(flags["min-width"], "min-width"),
					afterSec: parseNumberFlag(flags.after ?? flags.afterSec, "after"),
					beforeSec: parseNumberFlag(flags.before ?? flags.beforeSec, "before"),
					favoriteOnly: Boolean(flags.favorite || flags.favoriteOnly),
					sinceGeneration: parseNumberFlag(flags["since-generation"] ?? flags.sinceGeneration, "since-generation"),
					volume: flags.volume,
					columns: flags.cols !== undefined || flags.columns !== undefined ? parseNumberFlag(flags.cols ?? flags.columns, "cols") : 0,
					tileWidth: flags.width !== undefined ? parseNumberFlag(flags.width, "width") : 240,
					outputPath: flags.out ? resolve(String(flags.out)) : undefined,
				}),
			);
			console.log(JSON.stringify(out, null, 2));
			return;
		}
		if (sub === "stats") {
			console.log(JSON.stringify(await call("/app/media/stats", compactObject({ volume: flags.volume })), null, 2));
			return;
		}
		if (sub === "albums") {
			console.log(JSON.stringify(await call("/app/media/albums", compactObject({ type: flags.type || "all", volume: flags.volume })), null, 2));
			return;
		}
		if (sub === "thumbnail" || sub === "thumb" || sub === "thumbnails") {
			const sources = [
				...pos.map((s) => resolveMaybeLocal(s)),
				...(flags.sources ? String(flags.sources).split(",").map((s) => resolveMaybeLocal(s.trim())).filter(Boolean) : []),
			];
			if (sources.length === 0) throw new Error("Missing required source argument.\nUsage: pimedia media thumbnail <source...> [--width 320] [--out dir]");
			const out = await call(
				"/app/media/thumbnail",
				compactObject({
					...(sources.length > 1 ? { sources } : { source: sources[0] }),
					maxWidth: flags.width !== undefined ? parseNumberFlag(flags.width, "width") : 320,
					format: flags.format || "jpg",
					quality: flags.quality !== undefined ? parseNumberFlag(flags.quality, "quality") : 85,
					outputDir: flags.out ? resolveMaybeLocal(String(flags.out)) : undefined,
				}),
			);
			console.log(JSON.stringify(out, null, 2));
			return;
		}
		if (sub === "probe" || sub === "inspect") {
			const sources = [
				...pos.map((s) => resolveMaybeLocal(s)),
				...(flags.sources ? String(flags.sources).split(",").map((s) => resolveMaybeLocal(s.trim())).filter(Boolean) : []),
			];
			if (sources.length === 0) throw new Error("Missing required source argument.\nUsage: pimedia media probe <source...>");
			const body = sources.length > 1 ? { sources } : { source: sources[0] };
			console.log(JSON.stringify(await call("/app/media/inspect", body), null, 2));
			return;
		}
		if (sub === "analyze") {
			const source = requireSource(pos, "pimedia media analyze <source> [--include inspect,strip,scene_cuts,audio] [--buckets 12] [--width 240] [--out file]");
			const include = flags.include
				? String(flags.include).split(",").map((s) => s.trim()).filter(Boolean)
				: undefined;
			const out = await call(
				"/app/media/analyze",
				compactObject({
					source,
					include,
					buckets: flags.buckets !== undefined ? parseNumberFlag(flags.buckets, "buckets") : 12,
					tileWidth: flags.width !== undefined ? parseNumberFlag(flags.width, "width") : 240,
					columns: flags.cols !== undefined || flags.columns !== undefined ? parseNumberFlag(flags.cols ?? flags.columns, "cols") : 0,
					computeBeats: flags["no-beats"] ? false : true,
					speechDetectionMode: flags["speech-mode"] || flags.speechDetectionMode,
					outputPath: flags.out ? resolve(String(flags.out)) : undefined,
				}),
			);
			console.log(JSON.stringify(out, null, 2));
			return;
		}
		if (sub === "frames" || sub === "image") {
			const source = requireSource(pos, "pimedia media frames <source> [--times 0,1000,2000] [--interval 1000] [--exact] [--width 720] [--out dir]");
			const timestampsMs = flags.times ? String(flags.times).split(",").map((t) => parseDurationMs(t, "ms", "times")).filter((n) => n !== undefined) : [];
			const out = await call(
				"/app/media/frames",
				compactObject({
					source,
					timestampsMs,
					intervalMs: flags.interval !== undefined ? parseDurationMs(flags.interval, "ms", "interval") : 0,
					exact: flags.exact !== undefined ? Boolean(flags.exact) : undefined,
					maxWidth: flags.width !== undefined ? parseNumberFlag(flags.width, "width") : 720,
					outputDir: flags.out ? resolveMaybeLocal(String(flags.out)) : undefined,
					format: flags.format || "jpg",
					quality: flags.quality !== undefined ? parseNumberFlag(flags.quality, "quality") : 90,
				}),
			);
			console.log(JSON.stringify(out, null, 2));
			return;
		}
		if (sub === "strip") {
			const source = requireSource(pos, "pimedia media strip <source> [--buckets 12] [--beat-aligned] [--exact] [--cols 4] [--width 240] [--out file]");
			const timestampsMs = flags.times ? String(flags.times).split(",").map((t) => parseDurationMs(t, "ms", "times")).filter((n) => n !== undefined) : [];
			const out = await call(
				"/app/media/strip",
				compactObject({
					source,
					buckets: flags.buckets !== undefined ? parseNumberFlag(flags.buckets, "buckets") : 12,
					timestampsMs,
					beatAligned: Boolean(flags["beat-aligned"] || flags.beatAligned),
					exact: flags.exact !== undefined ? Boolean(flags.exact) : undefined,
					columns: flags.cols !== undefined || flags.columns !== undefined ? parseNumberFlag(flags.cols ?? flags.columns, "cols") : 0,
					tileWidth: flags.width !== undefined ? parseNumberFlag(flags.width, "width") : 240,
					outputPath: flags.out ? resolve(String(flags.out)) : undefined,
				}),
			);
			console.log(JSON.stringify(out, null, 2));
			return;
		}
		if (sub === "contact_sheet" || sub === "contact-sheet") {
			const sources = [
				...pos.map((s) => resolveMaybeLocal(s)),
				...(flags.sources ? String(flags.sources).split(",").map((s) => resolveMaybeLocal(s.trim())).filter(Boolean) : []),
			];
			if (sources.length === 0) {
				throw new Error("Missing required source argument.\nUsage: pimedia media contact-sheet <source...> [--cols 4] [--rows 3] [--width 320] [--out file]");
			}
			const out = await call(
				"/app/media/contact_sheet",
				compactObject({
					...(sources.length > 1 ? { sources } : { source: sources[0] }),
					columns: flags.cols !== undefined || flags.columns !== undefined ? parseNumberFlag(flags.cols ?? flags.columns, "cols") : undefined,
					rows: parseNumberFlag(flags.rows, "rows"),
					framesPerSource:
						flags["frames-per-source"] !== undefined || flags.framesPerSource !== undefined
							? parseNumberFlag(flags["frames-per-source"] ?? flags.framesPerSource, "frames-per-source")
							: undefined,
					tileWidth: flags.width !== undefined ? parseNumberFlag(flags.width, "width") : 320,
					outputPath: flags.out ? resolve(String(flags.out)) : undefined,
				}),
			);
			console.log(JSON.stringify(out, null, 2));
			return;
		}
		if (sub === "scene_cuts" || sub === "scene-cuts") {
			const source = requireSource(pos, "pimedia media scene-cuts <source> [--sheet] [--out file]");
			const out = await call("/app/media/scene_cuts", {
				source,
				contactSheet: Boolean(flags.sheet),
				outputPath: flags.out ? resolve(String(flags.out)) : undefined,
			});
			console.log(JSON.stringify(out, null, 2));
			return;
		}
		if (sub === "scan") {
			const source = requireSource(pos, "pimedia media scan <source> [--step 100|0] [--max-samples 180]");
			const stepMs =
				flags.step === undefined
					? 100
					: typeof flags.step === "string" && flags.step.trim().toLowerCase() === "everyframe"
						? "everyFrame"
						: parseDurationMs(flags.step, "ms", "step");
			const out = await call("/app/media/scan", {
				source,
				stepMs,
				maxSamples: flags["max-samples"] !== undefined ? parseNumberFlag(flags["max-samples"], "max-samples") : 180,
			});
			console.log(JSON.stringify(out, null, 2));
			return;
		}
		if (sub === "analyze_audio" || sub === "analyze-audio") {
			const sources = [
				...pos.map((s) => resolveMaybeLocal(s)),
				...(flags.sources ? String(flags.sources).split(",").map((s) => resolveMaybeLocal(s.trim())).filter(Boolean) : []),
			];
			if (sources.length === 0) {
				throw new Error("Missing required source argument.\nUsage: pimedia media analyze-audio <source...> [--no-beats] [--timeline] [--full]");
			}
			const summaryVal = flags.full ? false : flags.summary !== undefined ? Boolean(flags.summary) : undefined;
			const maxTimelinePoints = parseNumberFlag(flags["max-timeline-points"] ?? flags.maxTimelinePoints, "max-timeline-points");
			const out = await call(
				"/app/media/analyze_audio",
				compactObject({
					...(sources.length > 1 || flags.sources ? { sources } : { source: sources[0] }),
					computeBeats: flags["no-beats"] ? false : true,
					summary: summaryVal,
					timeline: flags.timeline !== undefined ? Boolean(flags.timeline) : undefined,
					maxTimelinePoints,
					speechDetectionMode: flags["speech-mode"] || flags.speechDetectionMode,
				}),
			);
			console.log(JSON.stringify(out, null, 2));
			return;
		}
		if (sub === "exif") {
			const source = requireSource(pos, "pimedia media exif <source> [--strip] [--in-place] [--out file]");
			const out = await call("/app/media/exif", {
				source,
				stripAll: Boolean(flags.strip || flags.stripAll),
				inPlace: Boolean(flags["in-place"] || flags.inPlace),
				outputPath: flags.out ? resolve(String(flags.out)) : undefined,
			});
			console.log(JSON.stringify(out, null, 2));
			return;
		}
		if (sub === "import") {
			if (!pos[0]) throw new Error("Missing required URI.\nUsage: pimedia media import <uri> [--out path]");
			const out = await call("/app/media/import", {
				uri: pos[0],
				destPath: flags.out ? resolve(String(flags.out)) : undefined,
			});
			console.log(JSON.stringify(out, null, 2));
			return;
		}
		if (sub === "save") {
			const path = requireSource(pos, "pimedia media save <file> [--name filename] [--album name] [--no-overwrite]");
			const out = await call(
				"/app/media/save",
				compactObject({
					path,
					displayName: flags.name,
					album: flags.album,
					overwrite: flags["no-overwrite"] ? false : flags.overwrite !== undefined ? Boolean(flags.overwrite) : true,
				}),
			);
			console.log(JSON.stringify(out, null, 2));
			return;
		}
	}

	if (group === "studio" || group === "render") {
		if (sub === "cache-clear" || sub === "cache_clear") {
			console.log(JSON.stringify(await call("/app/studio/cache_clear", {}), null, 2));
			return;
		}
		const body = await buildStudioBody(pos[0], flags);
		if (sub === "check") {
			console.log(JSON.stringify(await call("/app/studio/check", body), null, 2));
			return;
		}
		if (sub === "still" || sub === "pdf") {
			const rawMultiAt = flags.at ?? flags.time ?? flags["time-ms"] ?? flags.timeMs;
			if (sub === "still" && rawMultiAt !== undefined && String(rawMultiAt).includes(",")) {
				const rawList = String(rawMultiAt)
					.split(",")
					.map((s) => s.trim())
					.filter(Boolean);
				const timesMs = rawList.map((t) => parseDurationMs(t, "auto", "at"));
				const ext = flags.format ? String(flags.format).toLowerCase() : "png";
				const outDir = flags.out ? resolve(String(flags.out)) : resolve(process.cwd(), "stills");
				await mkdir(outDir, { recursive: true });
				const outputPaths = timesMs.map((tMs, idx) => {
					const secLabel = Number((tMs / 1000).toFixed(3));
					return join(outDir, `frame-${String(idx).padStart(2, "0")}-at-${secLabel}s.${ext}`);
				});
				const batchBody = {
					...body,
					timesMs,
					outputDir: outDir,
					outputPaths,
				};
				delete batchBody.timeMs;
				delete batchBody.outputPath;
				const res = await call("/app/studio/still", batchBody);
				const done = res.jobId ? await waitJob(res.jobId) : res;
				console.log(JSON.stringify(done, null, 2));
				return;
			}
			const out = await call(`/app/studio/${sub}`, body);
			console.log(JSON.stringify(out.jobId ? await waitJob(out.jobId) : out, null, 2));
			return;
		}
		if (sub === "preview" || sub === "render" || sub === "video") {
			const ep = sub === "preview" ? "/app/studio/preview" : "/app/studio/render";
			const started = await call(ep, body);
			const done = started.jobId ? await waitJob(started.jobId) : started;
			console.log(JSON.stringify(done, null, 2));
			return;
		}
	}

	throw new Error(`Unknown command: ${group} ${sub || ""}`);
}

const isEntryPoint = (() => {
	try {
		return Boolean(process.argv[1]) && realpathSync(process.argv[1]) === realpathSync(fileURLToPath(import.meta.url));
	} catch {
		return false;
	}
})();

if (isEntryPoint) {
	main().catch((err) => {
		console.error(err?.message || String(err));
		process.exit(1);
	});
}
