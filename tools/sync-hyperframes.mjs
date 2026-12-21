#!/usr/bin/env node
/**
 * Reproducible upstream sync script for heygen-com/hyperframes -> Pi Android offline media store.
 *
 * Usage:
 *   node tools/sync-hyperframes.mjs                  # Sync latest upstream main
 *   node tools/sync-hyperframes.mjs --ref v0.10.58   # Sync a specific git tag or commit SHA
 *   node tools/sync-hyperframes.mjs --full-registry  # Re-fetch every item in registry-bundle.json.br
 *
 * Syncs with strict upstream alignment (minimal deterministic CLI localization only):
 *   1. Registry: registry.json, catalog-index.json, registry-bundle.json.br (461+ items)
 *   2. Themes: CONTRACT.md, bold.css, editorial.css, neutral.css (verbatim)
 *   3. Official craft & spec docs: skills/hyperframes/references/* (+ types/*) and
 *      skills/hyperframes-registry/{references,examples}/* (upstream prose + pimedia CLI mapping)
 *   4. Official visual audit browser scripts (100% verbatim from packages/cli/src/commands/):
 *      motion-signature.browser.js, blank-span.browser.js, motion-sample.browser.js,
 *      layout-audit.browser.js, contrast-audit.browser.js
 *   5. Official shader transitions runtime (bundled from packages/shader-transitions/src/):
 *      runtime/shader-transitions.js (all 13 GLSL transitions + glitch alias)
 *   6. Upstream lockfile: app/src/main/assets/pi-media-v2/upstream-lock.json
 */

import { createHash } from "node:crypto";
import { existsSync } from "node:fs";
import { mkdir, readFile, rm, writeFile } from "node:fs/promises";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { brotliCompressSync, brotliDecompressSync, constants as zlibConstants } from "node:zlib";
import { execFileSync } from "node:child_process";

const REPO = "heygen-com/hyperframes";
const SCRIPT_DIR = dirname(fileURLToPath(import.meta.url));
const ROOT = resolve(SCRIPT_DIR, "..");
const MEDIA_ROOT = join(ROOT, "app/src/main/assets/pi-media-v2");
const SKILLS_ROOT = join(MEDIA_ROOT, "skills");
const RUNTIME_ROOT = join(MEDIA_ROOT, "runtime");
const AUDITS_ROOT = join(RUNTIME_ROOT, "audits");

const DESKTOP_ONLY_HF_REFS = new Set(["plugin-installation.md", "skill-lifecycle.md"]);
const DESKTOP_ONLY_REG_REFS = new Set(["contributing.md"]);
const UPSTREAM_AUDIT_SCRIPTS = [
	"motion-signature.browser.js",
	"blank-span.browser.js",
	"motion-sample.browser.js",
	"layout-audit.browser.js",
	"contrast-audit.browser.js",
];

function parseArgs(argv) {
	const opts = { ref: "main", fullRegistry: false };
	for (let i = 0; i < argv.length; i++) {
		if (argv[i] === "--ref" && argv[i + 1]) opts.ref = argv[++i];
		else if (argv[i] === "--full-registry") opts.fullRegistry = true;
	}
	return opts;
}

function ghHeaders() {
	const h = { "User-Agent": "pi-android-hyperframes-sync" };
	if (process.env.GITHUB_TOKEN) h.Authorization = `Bearer ${process.env.GITHUB_TOKEN}`;
	return h;
}

async function fetchJson(url) {
	const res = await fetch(url, { headers: ghHeaders() });
	if (!res.ok) throw new Error(`HTTP ${res.status} fetching ${url}`);
	return res.json();
}

async function fetchText(url) {
	const res = await fetch(url, { headers: ghHeaders() });
	if (!res.ok) throw new Error(`HTTP ${res.status} fetching ${url}`);
	return res.text();
}

function sha256(bufOrStr) {
	return createHash("sha256").update(bufOrStr).digest("hex");
}

/**
 * Minimal, transparent, auditable localization for upstream markdown references.
 * Preserves 100% of upstream craft guidance while mapping desktop `npx hyperframes`
 * invocations to Pi Android's offline `pimedia` CLI & local `media-audio-sfx` skill.
 */
export function localizeUpstreamMarkdown(text) {
	return text
		.replace(/\bnpx hyperframes audio\b/g, "pimedia media analyze-audio")
		.replace(/\bnpx hyperframes check\b/g, "pimedia studio check")
		.replace(/\bnpx hyperframes render\b/g, "pimedia studio render")
		.replace(/\bnpx hyperframes snapshot\b/g, "pimedia snapshot")
		.replace(/\bnpx hyperframes inspect\b/g, "pimedia studio check")
		.replace(/\bnpx hyperframes catalog\b/g, "pimedia catalog")
		.replace(/\bnpx hyperframes add\b/g, "pimedia add")
		.replace(/\bnpx hyperframes docs\b/g, "pimedia docs")
		.replace(/\bnpx hyperframes timeline\b/g, "pimedia timeline")
		.replace(/\bnpx hyperframes init\b/g, "pimedia init")
		.replace(/\bnpx hyperframes info\b/g, "pimedia info")
		.replace(/\bnpx hyperframes /g, "pimedia ")
		.replace(/`\/media-use`/g, "`media-audio-sfx`")
		.replace(/\(\/media-use\)/g, "(`media-audio-sfx`)");
}

async function syncDirectoryMarkdown(ref, remoteDir, localDir, skipSet = new Set()) {
	const entries = await fetchJson(`https://api.github.com/repos/${REPO}/contents/${remoteDir}?ref=${ref}`);
	await mkdir(localDir, { recursive: true });
	let count = 0;
	for (const entry of entries) {
		if (entry.type === "file" && entry.name.endsWith(".md")) {
			if (skipSet.has(entry.name)) continue;
			const raw = await fetchText(entry.download_url);
			const localized = localizeUpstreamMarkdown(raw);
			await writeFile(join(localDir, entry.name), localized, "utf8");
			count++;
		}
	}
	return count;
}

async function fetchDirectoryFilesRecursive(ref, repoDir, relPrefix = "", out = {}) {
	const entries = await fetchJson(`https://api.github.com/repos/${REPO}/contents/${repoDir}?ref=${ref}`);
	if (!Array.isArray(entries)) return out;
	const TEXT_EXT = /\.(?:html|htm|css|js|mjs|cjs|json|md|txt|svg|glsl|frag|vert|ts)$/i;
	for (const entry of entries) {
		const relPath = relPrefix ? `${relPrefix}/${entry.name}` : entry.name;
		if (entry.type === "dir") {
			if (entry.name === "source") continue;
			await fetchDirectoryFilesRecursive(ref, entry.path, relPath, out);
		} else if (entry.type === "file") {
			if (!TEXT_EXT.test(entry.name) || (entry.size && entry.size > 512 * 1024)) continue;
			out[relPath] = await fetchText(entry.download_url);
		}
	}
	return out;
}

async function syncRegistry(ref, fullRegistry) {
	const hfSkillDir = join(SKILLS_ROOT, "hyperframes");
	const regUrl = `https://raw.githubusercontent.com/${REPO}/${ref}/registry/registry.json`;
	const rawRegText = await fetchText(regUrl);
	const reg = JSON.parse(rawRegText);
	const items = Array.isArray(reg.items) ? reg.items : [];
	if (items.length === 0) throw new Error("Upstream registry.json returned 0 items");

	const bundlePath = join(hfSkillDir, "registry-bundle.json.br");
	let existingBundle = {};
	if (!fullRegistry && existsSync(bundlePath)) {
		existingBundle = JSON.parse(brotliDecompressSync(await readFile(bundlePath)).toString("utf8"));
	}

	const catalogPath = join(hfSkillDir, "catalog-index.json");
	const existingCatalogByName = new Map();
	if (existsSync(catalogPath)) {
		const prevCat = JSON.parse(await readFile(catalogPath, "utf8"));
		if (Array.isArray(prevCat)) {
			for (const entry of prevCat) existingCatalogByName.set(entry.name, entry);
		}
	}

	const nextBundle = {};
	const toFetch = [];

	for (const item of items) {
		const prevPacked = existingBundle[item.name];
		const hasExistingFiles =
			!fullRegistry &&
			prevPacked &&
			prevPacked.files &&
			Object.keys(prevPacked.files).length > 0;
		if (hasExistingFiles) {
			nextBundle[item.name] = prevPacked;
		} else {
			toFetch.push(item);
		}
	}

	console.log(`[registry] total=${items.length}, reused=${items.length - toFetch.length}, fetching=${toFetch.length}`);

	let idx = 0;
	async function worker() {
		while (idx < toFetch.length) {
			const item = toFetch[idx++];
			const shortType = String(item.type || "").replace(/^hyperframes:/, "");
			const pluralType = shortType === "component" ? "components" : shortType === "block" ? "blocks" : "examples";
			const repoDir = `registry/${pluralType}/${item.name}`;
			const filesMap = await fetchDirectoryFilesRecursive(ref, repoDir);
			if (Object.keys(filesMap).length === 0) {
				throw new Error(`Fetched 0 files for ${repoDir}`);
			}
			nextBundle[item.name] = {
				type: item.type,
				files: filesMap,
			};
			console.log(`  + synced ${item.type}:${item.name} (${Object.keys(filesMap).length} file(s))`);
		}
	}
	await Promise.all(Array.from({ length: Math.min(6, Math.max(1, toFetch.length)) }, () => worker()));

	const nextCatalog = [];
	for (const item of items) {
		const shortType = String(item.type || "").replace(/^hyperframes:/, "");
		const pluralType = shortType === "component" ? "components" : shortType === "block" ? "blocks" : "examples";
		const prevCat = existingCatalogByName.get(item.name);
		let meta = null;
		const packed = nextBundle[item.name];
		if (packed?.files?.["registry-item.json"]) {
			try {
				meta = JSON.parse(packed.files["registry-item.json"]);
			} catch {
				meta = null;
			}
		}
		nextCatalog.push({
			name: item.name,
			type: shortType,
			title: meta?.title || prevCat?.title || item.name,
			description: meta?.description || prevCat?.description || "",
			tags: Array.isArray(meta?.tags) ? meta.tags : Array.isArray(prevCat?.tags) ? prevCat.tags : [],
			href: prevCat?.href || `/catalog/${pluralType}/${item.name}`,
			preview:
				prevCat?.preview ||
				`https://static.heygen.ai/hyperframes-oss/docs/images/catalog/${pluralType}/${item.name}.png`,
		});
	}

	nextCatalog.sort((a, b) => a.name.localeCompare(b.name));

	await writeFile(join(hfSkillDir, "registry.json"), rawRegText, "utf8");
	await writeFile(catalogPath, `${JSON.stringify(nextCatalog, null, 2)}\n`, "utf8");

	const bundleJson = JSON.stringify(nextBundle);
	const compressed = brotliCompressSync(Buffer.from(bundleJson, "utf8"), {
		params: { [zlibConstants.BROTLI_PARAM_QUALITY]: 11 },
	});
	await writeFile(bundlePath, compressed);

	return {
		total: items.length,
		fetched: toFetch.length,
		bundleBytes: compressed.length,
	};
}

async function syncThemes(ref) {
	const entries = await fetchJson(`https://api.github.com/repos/${REPO}/contents/themes?ref=${ref}`);
	const themesDir = join(SKILLS_ROOT, "hyperframes/themes");
	await mkdir(themesDir, { recursive: true });
	const synced = [];
	for (const entry of entries) {
		if (entry.type !== "file") continue;
		const content = await fetchText(entry.download_url);
		await writeFile(join(themesDir, entry.name), content, "utf8");
		synced.push(entry.name);
	}
	return synced;
}

async function syncAuditScripts(ref) {
	await mkdir(AUDITS_ROOT, { recursive: true });
	const checksums = {};
	for (const name of UPSTREAM_AUDIT_SCRIPTS) {
		const url = `https://raw.githubusercontent.com/${REPO}/${ref}/packages/cli/src/commands/${name}`;
		const src = await fetchText(url);
		await writeFile(join(AUDITS_ROOT, name), src, "utf8");
		checksums[name] = { bytes: Buffer.byteLength(src, "utf8"), sha256: sha256(src).slice(0, 16) };
	}
	return checksums;
}

async function syncShaderTransitions(ref) {
	await mkdir(RUNTIME_ROOT, { recursive: true });
	const base = `https://raw.githubusercontent.com/${REPO}/${ref}/packages/shader-transitions/src`;
	const [commonTs, registryTs, webglTs, seamTs] = await Promise.all([
		fetchText(`${base}/shaders/common.ts`),
		fetchText(`${base}/shaders/registry.ts`),
		fetchText(`${base}/webgl.ts`),
		fetchText(`${base}/seamTransitionLoop.ts`),
	]);

	const tmpDir = join(ROOT, ".tmp-shader-build");
	await mkdir(join(tmpDir, "shaders"), { recursive: true });
	await writeFile(join(tmpDir, "shaders/common.ts"), commonTs, "utf8");
	await writeFile(join(tmpDir, "shaders/registry.ts"), registryTs, "utf8");
	await writeFile(join(tmpDir, "webgl.ts"), webglTs, "utf8");
	await writeFile(join(tmpDir, "seamTransitionLoop.ts"), seamTs, "utf8");
	await writeFile(
		join(tmpDir, "entry.ts"),
		[
			'export { vertSrc, H, NQ } from "./shaders/common.js";',
			'export { SHADER_NAMES, getFragSource, type ShaderName } from "./shaders/registry.js";',
			'export { DEFAULT_WIDTH, DEFAULT_HEIGHT, DEFAULT_ACCENT_COLORS, createContext, setupQuad, createProgram, createProgramWithVertex, createTexture, uploadTextureSource, renderShader, type AccentColors } from "./webgl.js";',
			'export { playSeamTransitionLoop, type SeamTransitionFrameSource, type SeamTransitionLoopHandle, type SeamTransitionLoopOptions } from "./seamTransitionLoop.js";',
		].join("\n"),
		"utf8",
	);

	const outFile = join(RUNTIME_ROOT, "shader-transitions.js");
	const esbuildCandidates = [
		join(ROOT, "node_modules/.bin/esbuild"),
		"/app/applet/node_modules/.bin/esbuild",
		"esbuild",
	];
	let esbuildBin = null;
	for (const c of esbuildCandidates) {
		if (c === "esbuild" || existsSync(c)) {
			try {
				execFileSync(c, ["--version"], { stdio: "ignore" });
				esbuildBin = c;
				break;
			} catch {
				// try next
			}
		}
	}
	if (!esbuildBin) {
		throw new Error("esbuild is required to bundle packages/shader-transitions/src into runtime/shader-transitions.js");
	}

	execFileSync(
		esbuildBin,
		[
			join(tmpDir, "entry.ts"),
			"--bundle",
			"--format=iife",
			"--global-name=HyperFramesShaderTransitions",
			"--platform=browser",
			"--target=es2020",
			`--outfile=${outFile}`,
		],
		{ stdio: "inherit" },
	);

	await rm(tmpDir, { recursive: true, force: true });

	const bundled = await readFile(outFile, "utf8");
	const header = `/* Auto-generated by tools/sync-hyperframes.mjs from ${REPO}@${ref} packages/shader-transitions/src */\n`;
	const finalCode = header + bundled;
	await writeFile(outFile, finalCode, "utf8");

	const shaderNames = [...registryTs.matchAll(/^\s*"([a-z0-9-]+)"\s*:\s*\{/gm)].map((m) => m[1]);
	return {
		shaderCount: shaderNames.length,
		shaderNames,
		bytes: Buffer.byteLength(finalCode, "utf8"),
		sha256: sha256(finalCode).slice(0, 16),
	};
}

async function main() {
	const opts = parseArgs(process.argv.slice(2));
	const [commitInfo, latestRelease] = await Promise.all([
		fetchJson(`https://api.github.com/repos/${REPO}/commits/${opts.ref}`),
		fetchJson(`https://api.github.com/repos/${REPO}/releases/latest`).catch(() => ({ tag_name: "unknown" })),
	]);
	const pinnedSha = commitInfo.sha;
	const tag = latestRelease.tag_name || opts.ref;
	console.log(`Syncing ${REPO} @ ${pinnedSha.slice(0, 12)} (latest release: ${tag})`);

	const registry = await syncRegistry(pinnedSha, opts.fullRegistry);
	const themes = await syncThemes(pinnedSha);

	const hfRefsCount = await syncDirectoryMarkdown(
		pinnedSha,
		"skills/hyperframes/references",
		join(SKILLS_ROOT, "hyperframes/references"),
		DESKTOP_ONLY_HF_REFS,
	);
	const hfTypesCount = await syncDirectoryMarkdown(
		pinnedSha,
		"skills/hyperframes/references/types",
		join(SKILLS_ROOT, "hyperframes/references/types"),
	);
	const regRefsCount = await syncDirectoryMarkdown(
		pinnedSha,
		"skills/hyperframes-registry/references",
		join(SKILLS_ROOT, "hyperframes-registry/references"),
		DESKTOP_ONLY_REG_REFS,
	);
	const regExCount = await syncDirectoryMarkdown(
		pinnedSha,
		"skills/hyperframes-registry/examples",
		join(SKILLS_ROOT, "hyperframes-registry/examples"),
	);

	const lutsRaw = await fetchText(
		`https://raw.githubusercontent.com/${REPO}/${pinnedSha}/skills/media-use/luts/index.json`,
	);
	await writeFile(join(SKILLS_ROOT, "media-audio-sfx/luts/index.json"), lutsRaw, "utf8");

	const audits = await syncAuditScripts(pinnedSha);
	const shaders = await syncShaderTransitions(pinnedSha);

	const lock = {
		repo: REPO,
		releaseTag: tag,
		commit: pinnedSha,
		syncedAt: new Date().toISOString(),
		registry,
		themes,
		references: {
			hyperframes: hfRefsCount,
			hyperframesTypes: hfTypesCount,
			hyperframesRegistry: regRefsCount,
			hyperframesRegistryExamples: regExCount,
		},
		runtime: {
			shaderTransitions: shaders,
			audits,
		},
		notes: [
			"style-sampling is intentionally omitted: upstream templates are HeyGen Pro cloud-gated and absent from the OSS repo.",
			"plugin-installation.md, skill-lifecycle.md, and contributing.md are desktop/OSS-PR docs and omitted.",
			"reverse-any-video and media-audio-sfx references keep Pi Android native Media3/MediaStore localization.",
		],
	};

	await writeFile(join(MEDIA_ROOT, "upstream-lock.json"), `${JSON.stringify(lock, null, 2)}\n`, "utf8");
	console.log("\n=== SYNC COMPLETE ===");
	console.log(JSON.stringify(lock, null, 2));
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
	main().catch((err) => {
		console.error(err);
		process.exit(1);
	});
}
