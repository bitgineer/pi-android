import assert from "node:assert/strict";
import { execFile } from "node:child_process";
import { chmod, mkdtemp, mkdir, readFile, rm, writeFile } from "node:fs/promises";
import { createServer } from "node:http";
import { homedir, tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { promisify } from "node:util";
import {
	buildStudioBody,
	parseBridgeResponse,
	parseDurationMs,
	parseFlags,
	parseHtmlTimeline,
	resolveMaybeLocal,
} from "../app/src/main/assets/pi-media-v2/pimedia.mjs";

const execFileAsync = promisify(execFile);
const REPO_ROOT = resolve(dirname(fileURLToPath(import.meta.url)), "..");
const PIMEDIA_PATH = join(REPO_ROOT, "app/src/main/assets/pi-media-v2/pimedia.mjs");
const SKILLS_DIR = join(REPO_ROOT, "app/src/main/assets/pi-media-v2/skills");

test("parseDurationMs parses ms, s, m, mm:ss, and rejects invalid/negative values", () => {
	assert.equal(parseDurationMs("1500ms", "auto", "at"), 1500);
	assert.equal(parseDurationMs("1.5s", "auto", "at"), 1500);
	assert.equal(parseDurationMs("1.5", "auto", "at"), 1500);
	assert.equal(parseDurationMs("200s", "auto", "at"), 200_000);
	assert.equal(parseDurationMs("1500", "auto", "at"), 1500);
	assert.equal(parseDurationMs("0", "auto", "at"), 0);
	assert.equal(parseDurationMs("1m30s", "auto", "at"), 90_000);
	assert.equal(parseDurationMs("01:02.5", "auto", "at"), 62_500);
	assert.equal(parseDurationMs("5s", "ms", "duration"), 5000);
	assert.equal(parseDurationMs("5000", "ms", "duration"), 5000);
	assert.equal(parseDurationMs("2500ms", "ms", "duration"), 2500);
	assert.throws(() => parseDurationMs("abc", "auto", "at"), /Invalid --at/);
	assert.throws(() => parseDurationMs("-1s", "auto", "at"), /must be >= 0/);
	assert.throws(() => parseDurationMs("-5", "auto", "at"), /must be >= 0/);
});

test("parseFlags does not let boolean flags swallow positional args and allows negative numbers", () => {
	const r1 = parseFlags(["--save", "index.html", "--out", "out.mp4"]);
	assert.deepEqual(r1.pos, ["index.html"]);
	assert.equal(r1.flags.save, true);
	assert.equal(r1.flags.out, "out.mp4");

	const r2 = parseFlags(["--exact", "clip.mp4", "--width", "720"]);
	assert.deepEqual(r2.pos, ["clip.mp4"]);
	assert.equal(r2.flags.exact, true);
	assert.equal(r2.flags.width, "720");

	const r3 = parseFlags(["--save=false", "--no-cache", "proj/", "--at", "-1"]);
	assert.deepEqual(r3.pos, ["proj/"]);
	assert.equal(r3.flags.save, false);
	assert.equal(r3.flags["no-cache"], true);
	assert.equal(r3.flags.at, "-1");

	const r4 = parseFlags(["--strip", "--in-place", "--", "-weird-name.jpg"]);
	assert.deepEqual(r4.pos, ["-weird-name.jpg"]);
	assert.equal(r4.flags.strip, true);
	assert.equal(r4.flags["in-place"], true);
});

test("parseBridgeResponse handles non-JSON errors gracefully without SyntaxError", () => {
	assert.deepEqual(parseBridgeResponse('{"ok":true,"id":"1"}', 200, true), { ok: true, id: "1" });
	assert.throws(
		() => parseBridgeResponse("<html>502 Bad Gateway</html>", 502, false),
		/\[502\] Bridge returned non-JSON error: <html>502 Bad Gateway<\/html>/,
	);
	assert.throws(
		() => parseBridgeResponse('{"ok":false,"code":"NOT_FOUND","reason":"missing","hint":"check path"}', 404, false),
		/\[NOT_FOUND\] missing\nHint: check path/,
	);
});

test("buildStudioBody sets ONLY projectDir for directories, ONLY htmlPath for HTML, and lets CLI override JSON spec", async () => {
	const dir = await mkdtemp(join(tmpdir(), "pimedia-test-"));
	try {
		const projDir = join(dir, "my-video");
		await mkdir(projDir, { recursive: true });
		const htmlFile = join(projDir, "index.html");
		await writeFile(htmlFile, '<div data-composition-id="demo" data-width="1080" data-height="1920" data-fps="30" data-duration="4s"></div>');

		// 1. Directory target sets ONLY projectDir
		const dirBody = await buildStudioBody(projDir, { at: "1.5s", duration: "5s", "no-cache": true });
		assert.equal(dirBody.projectDir, projDir);
		assert.equal(dirBody.htmlPath, undefined);
		assert.equal(dirBody.timeMs, 1500);
		assert.equal(dirBody.durationMs, 5000);
		assert.equal(dirBody.useCache, false);

		// 2. HTML target sets ONLY htmlPath (also accepts --time / --time-ms aliases for --at)
		const htmlBody = await buildStudioBody(htmlFile, { at: "1500ms", codec: "h265", save: true });
		assert.equal(htmlBody.htmlPath, htmlFile);
		assert.equal(htmlBody.projectDir, undefined);
		assert.equal(htmlBody.timeMs, 1500);
		assert.equal(htmlBody.videoMime, "video/hevc");
		assert.equal(htmlBody.saveToGallery, true);

		const timeAliasBody = await buildStudioBody(htmlFile, { time: "2.5s" });
		assert.equal(timeAliasBody.timeMs, 2500);
		const timeMsAliasBody = await buildStudioBody(htmlFile, { "time-ms": "1200" });
		assert.equal(timeMsAliasBody.timeMs, 1200);

		// 3. JSON spec preserves relative htmlPath/projectDir AND CLI overrides JSON values
		const specPath = join(dir, "spec.json");
		await writeFile(
			specPath,
			JSON.stringify({
				htmlPath: "my-video/index.html",
				width: 720,
				height: 1280,
				fps: 24,
				outputPath: "/tmp/old.mp4",
				saveToGallery: true,
			}),
		);
		const jsonBody = await buildStudioBody(specPath, { width: "1080", out: join(dir, "override.mp4") });
		assert.equal(jsonBody.htmlPath, htmlFile);
		assert.equal(jsonBody.width, 1080);
		assert.equal(jsonBody.height, 1280);
		assert.equal(jsonBody.fps, 24);
		assert.equal(jsonBody.outputPath, join(dir, "override.mp4"));
		// saveToGallery from JSON spec is NOT clobbered when --save was not passed on CLI
		assert.equal(jsonBody.saveToGallery, true);

		// 4. Missing target throws clear usage error
		await assert.rejects(() => buildStudioBody(undefined, {}), /Missing target/);
	} finally {
		await rm(dir, { recursive: true, force: true });
	}
});

test("parseHtmlTimeline extracts clean composition metadata without legacy grade fields", () => {
	const parsed = parseHtmlTimeline(
		'<div data-composition-id="hero" data-width="1920" data-height="1080" data-fps="60" data-duration="8s"><video id="v1" src="a.mp4" data-start="0s" data-duration="8s"></video></div>',
	);
	assert.equal(parsed.compositionId, "hero");
	assert.equal(parsed.width, 1920);
	assert.equal(parsed.height, 1080);
	assert.equal(parsed.fps, 60);
	assert.equal(parsed.clips.length, 1);
	assert.equal("grade" in parsed.clips[0], false);
});

test("CLI end-to-end: offline commands, subcommand --help, and mock bridge render/error flow", async () => {
	const dir = await mkdtemp(join(tmpdir(), "pimedia-e2e-"));
	let lastReq = null;
	let returnPlainError = false;
	const server = createServer((req, res) => {
		let raw = "";
		req.on("data", (c) => (raw += c));
		req.on("end", () => {
			if (returnPlainError) {
				res.writeHead(502, { "Content-Type": "text/plain" });
				res.end("upstream bridge crashed");
				return;
			}
			lastReq = { url: req.url, auth: req.headers.authorization, body: JSON.parse(raw || "{}") };
			res.writeHead(200, { "Content-Type": "application/json" });
			res.end(JSON.stringify({ ok: true, tier: "tier2_hyperframes_oes", echoed: lastReq.body }));
		});
	});
	await new Promise((r) => server.listen(0, "127.0.0.1", r));
	const { port } = server.address();
	const bridgeFile = join(dir, "device-bridge.json");
	await writeFile(bridgeFile, JSON.stringify({ port, token: "test-tok", skillsDir: SKILLS_DIR }));

	const env = { ...process.env, PI_ANDROID_BRIDGE_FILE: bridgeFile, PIMEDIA_SKILLS_DIR: SKILLS_DIR };

	try {
		// Offline catalog & sfx & themes
		const cat = JSON.parse((await execFileAsync(process.execPath, [PIMEDIA_PATH, "catalog", "--query", "caption", "--limit", "5"], { env })).stdout);
		assert.equal(cat.source, "bundled-offline");
		assert.ok(cat.total >= 450, `Expected >=450 items, got ${cat.total}`);
		assert.ok(cat.count > 0);

		const sfx = JSON.parse((await execFileAsync(process.execPath, [PIMEDIA_PATH, "sfx", "whoosh"], { env })).stdout);
		assert.ok(sfx.count > 0);

		const themes = JSON.parse((await execFileAsync(process.execPath, [PIMEDIA_PATH, "themes"], { env })).stdout);
		assert.equal(themes.themes.length, 3);

		// Subcommand --help
		const stillHelp = (await execFileAsync(process.execPath, [PIMEDIA_PATH, "still", "--help"], { env })).stdout;
		assert.match(stillHelp, /pimedia still/);

		// `pimedia render --save index.html --duration 5s` must NOT swallow index.html
		const htmlPath = join(dir, "index.html");
		await writeFile(htmlPath, '<div data-composition-id="demo" data-width="1080" data-height="1920" data-fps="30" data-duration="5s"></div>');
		const rendered = JSON.parse(
			(await execFileAsync(process.execPath, [PIMEDIA_PATH, "render", "--save", htmlPath, "--duration", "5s"], { env })).stdout,
		);
		assert.equal(rendered.ok, true);
		assert.equal(lastReq.url, "/app/studio/render");
		assert.equal(lastReq.body.htmlPath, htmlPath);
		assert.equal(lastReq.body.projectDir, undefined);
		assert.equal(lastReq.body.saveToGallery, true);
		assert.equal(lastReq.body.durationMs, 5000);

		// `pimedia still index.html --at 1500ms`
		await execFileAsync(process.execPath, [PIMEDIA_PATH, "still", htmlPath, "--at", "1500ms"], { env });
		assert.equal(lastReq.url, "/app/studio/still");
		assert.equal(lastReq.body.timeMs, 1500);

		// `pimedia media frames clip.mp4 --times 0,1000` must omit `exact` when --exact is not passed
		await execFileAsync(process.execPath, [PIMEDIA_PATH, "media", "frames", join(dir, "clip.mp4"), "--times", "0,1000"], { env });
		assert.equal(lastReq.url, "/app/media/frames");
		assert.equal("exact" in lastReq.body, false);

		// `pimedia media scan clip.mp4 --step everyFrame` passes "everyFrame" through
		await execFileAsync(process.execPath, [PIMEDIA_PATH, "media", "scan", join(dir, "clip.mp4"), "--step", "everyFrame"], { env });
		assert.equal(lastReq.url, "/app/media/scan");
		assert.equal(lastReq.body.stepMs, "everyFrame");

		// Legacy CapCut command `media-treatment` is cleanly removed
		await assert.rejects(
			() => execFileAsync(process.execPath, [PIMEDIA_PATH, "media-treatment", "--capabilities"], { env }),
			/Unknown command: media-treatment/,
		);

		// Non-JSON 502 error from bridge does NOT throw raw SyntaxError
		returnPlainError = true;
		await assert.rejects(
			() => execFileAsync(process.execPath, [PIMEDIA_PATH, "health"], { env }),
			/\[502\] Bridge returned non-JSON error: upstream bridge crashed/,
		);
	} finally {
		server.close();
		await rm(dir, { recursive: true, force: true });
	}
});

test("resolveMaybeLocal strips leading @, preserves file:// and content://, and expands ~/", () => {
	assert.equal(resolveMaybeLocal("file:///sdcard/a.mp4"), "file:///sdcard/a.mp4");
	assert.equal(resolveMaybeLocal("@content://media/external/video/media/42"), "content://media/external/video/media/42");
	assert.equal(resolveMaybeLocal("~/videos/a.mp4"), resolve(join(homedir(), "videos/a.mp4")));
	assert.equal(resolveMaybeLocal("@~/clip.mp4"), resolve(join(homedir(), "clip.mp4")));
});

test("CLI upstream parity: init, docs, info, multi-timestamp still, --target-size-mb, --vars, and executable /bin/sh wrapper", async () => {
	const dir = await mkdtemp(join(tmpdir(), "pimedia-parity-"));
	const requests = [];
	const server = createServer((req, res) => {
		let raw = "";
		req.on("data", (c) => (raw += c));
		req.on("end", () => {
			const body = JSON.parse(raw || "{}");
			requests.push({ url: req.url, body });
			res.writeHead(200, { "Content-Type": "application/json" });
			if (Array.isArray(body.timesMs)) {
				res.end(JSON.stringify({
					ok: true,
					count: body.timesMs.length,
					outputDir: body.outputDir,
					frames: body.timesMs.map((tMs, i) => ({ timeMs: tMs, outputPath: body.outputPaths?.[i] })),
				}));
			} else {
				res.end(JSON.stringify({ ok: true, outputPath: body.outputPath || join(dir, "mock.png"), timeMs: body.timeMs }));
			}
		});
	});
	await new Promise((r) => server.listen(0, "127.0.0.1", r));
	const { port } = server.address();
	const bridgeFile = join(dir, "device-bridge.json");
	await writeFile(bridgeFile, JSON.stringify({ port, token: "test-tok", skillsDir: SKILLS_DIR }));

	// Build an executable #!/bin/sh wrapper identical to DeviceBridgeController.buildPimediaWrapperScript
	const wrapperPath = join(dir, "pimedia");
	await writeFile(wrapperPath, `#!/bin/sh\nexec "${process.execPath}" "${PIMEDIA_PATH}" "$@"\n`, "utf8");
	await chmod(wrapperPath, 0o755);

	const env = { ...process.env, PI_ANDROID_BRIDGE_FILE: bridgeFile, PIMEDIA_SKILLS_DIR: SKILLS_DIR };

	try {
		// 1. Direct execution via #!/bin/sh wrapper (no /usr/bin/env dependency)
		const projDir = join(dir, "scaffolded");
		const initOut = JSON.parse(
			(await execFileAsync(wrapperPath, ["init", projDir, "--width", "1280", "--height", "720", "--fps", "24", "--duration", "6s", "--theme", "bold", "--title", "Hello Pi"], { env })).stdout,
		);
		assert.equal(initOut.ok, true);
		assert.equal(initOut.width, 1280);
		assert.equal(initOut.height, 720);
		assert.equal(initOut.fps, 24);
		const htmlContent = await readFile(join(projDir, "index.html"), "utf8");
		assert.match(htmlContent, /Hello Pi/);
		assert.match(htmlContent, /bold\.css/);

		// 2. `pimedia info` parses composition metadata & clips
		const infoOut = JSON.parse((await execFileAsync(wrapperPath, ["info", projDir], { env })).stdout);
		assert.equal(infoOut.width, 1280);
		assert.equal(infoOut.height, 720);
		assert.equal(infoOut.fps, 24);

		// 3. `pimedia docs list` & `pimedia docs format` & `pimedia docs troubleshooting`
		const docsList = JSON.parse((await execFileAsync(wrapperPath, ["docs", "list"], { env })).stdout);
		assert.ok(docsList.topics.includes("format"));
		assert.ok(docsList.topics.includes("troubleshooting"));
		const formatDoc = (await execFileAsync(wrapperPath, ["docs", "format"], { env })).stdout;
		assert.match(formatDoc, /Composition format/);

		// 4. Multi-timestamp `pimedia still --at 0.5s,1.5s,3.0s -o stillsDir`
		const stillsDir = join(dir, "stills");
		const multiStill = JSON.parse(
			(await execFileAsync(wrapperPath, ["still", projDir, "--at", "0.5s,1.5s,3.0s", "--no-end", "-o", stillsDir], { env })).stdout,
		);
		assert.equal(multiStill.ok, true);
		assert.equal(multiStill.count, 3);
		const batchStillReq = requests[requests.length - 1];
		assert.equal(batchStillReq.url, "/app/studio/still");
		assert.deepEqual(batchStillReq.body.timesMs, [500, 1500, 3000]);
		assert.equal("timeMs" in batchStillReq.body, false);
		assert.equal("outputPath" in batchStillReq.body, false);
		assert.equal(batchStillReq.body.outputDir, stillsDir);
		assert.match(batchStillReq.body.outputPaths[0], /frame-00-at-0\.5s\.png$/);
		assert.match(batchStillReq.body.outputPaths[2], /frame-02-at-3s\.png$/);

		// 5. `--target-size-mb` & `--vars` forwarded cleanly to `/app/studio/render`
		await execFileAsync(
			wrapperPath,
			["render", projDir, "--target-size-mb", "0.5", "--vars", '{"title":"Custom"}', "--save", "--no-overwrite", "-o", join(dir, "out.mp4")],
			{ env },
		);
		const renderReq = requests[requests.length - 1];
		assert.equal(renderReq.url, "/app/studio/render");
		assert.equal(renderReq.body.targetSizeMb, 0.5);
		assert.deepEqual(renderReq.body.variables, { title: "Custom" });
		assert.equal(renderReq.body.saveToGallery, true);
		assert.equal(renderReq.body.overwrite, false);

		// 6. `pimedia render check .` and `pimedia render check index.html` route as projectDir / htmlPath (never timeline JSON)
		await execFileAsync(wrapperPath, ["render", "check", "."], { env, cwd: projDir });
		const checkDotReq = requests[requests.length - 1];
		assert.equal(checkDotReq.url, "/app/studio/check");
		assert.equal(checkDotReq.body.projectDir, projDir);
		assert.equal(checkDotReq.body.htmlPath, undefined);

		await execFileAsync(wrapperPath, ["render", "check", "index.html"], { env, cwd: projDir });
		const checkHtmlReq = requests[requests.length - 1];
		assert.equal(checkHtmlReq.url, "/app/studio/check");
		assert.equal(checkHtmlReq.body.htmlPath, join(projDir, "index.html"));
		assert.equal(checkHtmlReq.body.projectDir, undefined);

		// 7. Batch `pimedia media analyze-audio` & `probe` with --timeline --max-timeline-points
		await execFileAsync(
			wrapperPath,
			["media", "analyze-audio", join(dir, "a.mp4"), join(dir, "b.mp4"), "--timeline", "--max-timeline-points", "60"],
			{ env },
		);
		const audioBatchReq = requests[requests.length - 1];
		assert.equal(audioBatchReq.url, "/app/media/analyze_audio");
		assert.deepEqual(audioBatchReq.body.sources, [join(dir, "a.mp4"), join(dir, "b.mp4")]);
		assert.equal(audioBatchReq.body.timeline, true);
		assert.equal(audioBatchReq.body.maxTimelinePoints, 60);

		// 8. `pimedia media save` defaults overwrite=true and honors --no-overwrite
		await execFileAsync(wrapperPath, ["media", "save", join(dir, "out.mp4"), "--name", "final.mp4"], { env });
		assert.equal(requests[requests.length - 1].url, "/app/media/save");
		assert.equal(requests[requests.length - 1].body.overwrite, true);

		await execFileAsync(wrapperPath, ["media", "save", join(dir, "out.mp4"), "--no-overwrite"], { env });
		assert.equal(requests[requests.length - 1].body.overwrite, false);
	} finally {
		server.close();
		await rm(dir, { recursive: true, force: true });
	}
});

test("pimedia resolves co-located skills offline without PIMEDIA_SKILLS_DIR or device-bridge.json", async () => {
	const emptyHome = await mkdtemp(join(tmpdir(), "pimedia-isolated-home-"));
	try {
		const env = {
			PATH: process.env.PATH || "/usr/bin:/bin",
			HOME: emptyHome,
		};
		const { stdout: themesOut } = await execFileAsync(process.execPath, [PIMEDIA_PATH, "themes", "list", "--json"], { env });
		const themes = JSON.parse(themesOut);
		assert.ok(Array.isArray(themes.themes) && themes.themes.length >= 3, "Expected bundled themes from co-located skills/");

		const { stdout: sfxOut } = await execFileAsync(process.execPath, [PIMEDIA_PATH, "sfx", "list", "--json"], { env });
		const sfx = JSON.parse(sfxOut);
		assert.ok(Array.isArray(sfx.items) && sfx.items.length >= 10, "Expected bundled SFX from co-located skills/");
	} finally {
		await rm(emptyHome, { recursive: true, force: true });
	}
});

test("pimedia add isolates multiple templates in shared directory and protects against silent overwrites", async () => {
	const dir = await mkdtemp(join(tmpdir(), "pimedia-add-iso-"));
	const env = { ...process.env, PIMEDIA_SKILLS_DIR: SKILLS_DIR };
	try {
		const refsDir = join(dir, "_refs");

		// 1. Sequential installs into the same `_refs` directory land in `_refs/<name>/` without clobbering
		const r1 = JSON.parse((await execFileAsync(process.execPath, [PIMEDIA_PATH, "add", "ai-answer-rank", refsDir], { env })).stdout);
		const r2 = JSON.parse((await execFileAsync(process.execPath, [PIMEDIA_PATH, "add", "ai-chat-reveal", refsDir], { env })).stdout);
		assert.equal(r1.ok, true);
		assert.equal(r2.ok, true);
		assert.equal(r1.destDir, join(refsDir, "ai-answer-rank"));
		assert.equal(r2.destDir, join(refsDir, "ai-chat-reveal"));
		assert.ok(r1.files.length > 0 && r2.files.length > 0);
		assert.ok((await readFile(r1.files[0], "utf8")).length > 0);
		assert.ok((await readFile(r2.files[0], "utf8")).length > 0);

		// 2. Re-installing the same template without --overwrite must refuse to overwrite
		await assert.rejects(
			() => execFileAsync(process.execPath, [PIMEDIA_PATH, "add", "ai-answer-rank", refsDir], { env }),
			/Refusing to overwrite.*--overwrite/i,
		);

		// 3. Re-installing with --overwrite succeeds cleanly
		const r1Overwrite = JSON.parse(
			(await execFileAsync(process.execPath, [PIMEDIA_PATH, "add", "ai-answer-rank", refsDir, "--overwrite"], { env })).stdout,
		);
		assert.equal(r1Overwrite.ok, true);
		assert.equal(r1Overwrite.destDir, join(refsDir, "ai-answer-rank"));

		// 4. Batch multi-template install in one command isolates each slug under --dir
		const batchDir = join(dir, "_refs_batch");
		const batch = JSON.parse(
			(await execFileAsync(process.execPath, [PIMEDIA_PATH, "add", "ai-answer-rank", "ai-chat-reveal", "--dir", batchDir], { env })).stdout,
		);
		assert.equal(batch.ok, true);
		assert.equal(batch.count, 2);
		assert.deepEqual(
			batch.items.map((x) => x.destDir),
			[join(batchDir, "ai-answer-rank"), join(batchDir, "ai-chat-reveal")],
		);

		// 5. Explicit --flat installs a single template directly into target directory
		const flatDir = join(dir, "flat-single");
		const rFlat = JSON.parse((await execFileAsync(process.execPath, [PIMEDIA_PATH, "add", "ai-answer-rank", flatDir, "--flat"], { env })).stdout);
		assert.equal(rFlat.ok, true);
		assert.equal(rFlat.destDir, flatDir);
	} finally {
		await rm(dir, { recursive: true, force: true });
	}
});

test("upstream HyperFrames sync bundles 461 registry items, 13 shader transitions, 5 audit scripts, and pimedia shaders", async () => {
	const env = { ...process.env, PI_MEDIA_SKILLS_DIR: SKILLS_DIR };
	const mediaRoot = resolve(SKILLS_DIR, "..");

	// 1. upstream-lock.json metadata
	const lock = JSON.parse(await readFile(join(mediaRoot, "upstream-lock.json"), "utf8"));
	assert.equal(lock.repo, "heygen-com/hyperframes");
	assert.ok(lock.registry.total >= 461, `expected >= 461 registry items, got ${lock.registry.total}`);
	assert.equal(lock.runtime.shaderTransitions.shaderCount, 13);

	// 2. All 5 upstream visual audit scripts exist verbatim
	for (const scriptName of [
		"motion-signature.browser.js",
		"blank-span.browser.js",
		"motion-sample.browser.js",
		"layout-audit.browser.js",
		"contrast-audit.browser.js",
	]) {
		const txt = await readFile(join(mediaRoot, "runtime/audits", scriptName), "utf8");
		assert.ok(txt.length > 1000, `audit script ${scriptName} must be non-empty`);
	}

	// 3. `pimedia shaders` reports all 13 bundled shader transitions and local WebView URL
	const shadersOut = JSON.parse((await execFileAsync(process.execPath, [PIMEDIA_PATH, "shaders"], { env })).stdout);
	assert.equal(shadersOut.source, "bundled-offline");
	assert.equal(shadersOut.webViewUrl, "/pi-runtime/shader-transitions.js");
	assert.equal(shadersOut.count, 13);
	assert.ok(shadersOut.shaders.includes("chromatic-split"));
	assert.ok(shadersOut.shaders.includes("domain-warp"));

	// 4. Newly synced registry items are searchable 100% offline
	const catOut = JSON.parse((await execFileAsync(process.execPath, [PIMEDIA_PATH, "catalog", "--query", "mascot-rig"], { env })).stdout);
	assert.ok(catOut.total >= 461);
	assert.ok(catOut.items.some((x) => x.name === "mascot-rig"));
});


