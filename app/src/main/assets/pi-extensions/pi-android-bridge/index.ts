/**
 * Built-in Pi extension (`builtin:pi-android-bridge`) — Media Architecture v4.
 *
 * 4 focused native Android tools across 4 opt-in capability groups:
 *  - `media_library`    [direct]   MediaStore list (with duration/width/date SQL filters)/albums, batch inspect, EXIF/XMP edit/strip, frames (video+image), timeline strip, contact_sheet, scene_cuts, GPU scan, BS.1770-5 analyze_audio, import, save
 *  - `studio`           [direct]   3-Tier Media3 1.11 hardware pipeline + HyperFrames WebView OES (check / still / preview / render / pdf / cache_clear): lossless passthrough, hardware decode/mix/encode, HTML/CSS/SVG/WebGL OES overlay, in-pipeline verifyFrames
 *  - `android_shizuku`  [direct]   Full Android shell via official Shizuku UserService (ADB/root, packages, props)
 *  - `web_browser`      [direct]   Dual-mode Chromium WebView browser (headless background + interactive foreground takeover, open, eval, click, type, scroll, extract, screenshot, pdf, network, cookies, request_user, close)
 *
 * Also exposes the 5 bundled media skills via `resources_discover` (zero recursive PRoot crawl)
 * ONLY when at least one media/studio capability is active.
 */
import {
	DEFAULT_MAX_BYTES,
	DEFAULT_MAX_LINES,
	type ExtensionAPI,
	truncateHead,
} from "@earendil-works/pi-coding-agent";
import {
	bridgeCall,
	bridgeHealth,
	computeRenderMaxWaitMs,
	type InlineImageContent,
	type JobStatus,
	loadCurrentSkillPaths,
	loadInitialUsableCapabilities,
	loadInlineImageWithReason,
	waitForJob,
} from "./client.ts";

// Zero-dependency JSON Schema 7 builder (0 `anyOf` nodes, 0 typebox bundle overhead).
const OPTIONAL_SCHEMA = Symbol("pi.optional");
type JsonSchemaNode = Record<string, unknown> & { [OPTIONAL_SCHEMA]?: boolean };
type Static<_T> = Record<string, any>;

const StringEnum = (values: readonly string[], opts?: Record<string, unknown>): JsonSchemaNode => ({
	...(opts ?? {}),
	type: "string",
	enum: [...values],
});

const Type = {
	String: (opts?: Record<string, unknown>): JsonSchemaNode => ({ ...(opts ?? {}), type: "string" }),
	Number: (opts?: Record<string, unknown>): JsonSchemaNode => ({ ...(opts ?? {}), type: "number" }),
	Boolean: (opts?: Record<string, unknown>): JsonSchemaNode => ({ ...(opts ?? {}), type: "boolean" }),
	Any: (opts?: Record<string, unknown>): JsonSchemaNode => ({ ...(opts ?? {}) }),
	Array: (items: JsonSchemaNode, opts?: Record<string, unknown>): JsonSchemaNode => ({
		...(opts ?? {}),
		type: "array",
		items,
	}),
	Record: (_key: JsonSchemaNode, value: JsonSchemaNode, opts?: Record<string, unknown>): JsonSchemaNode => ({
		...(opts ?? {}),
		type: "object",
		additionalProperties: value,
	}),
	Optional: (schema: JsonSchemaNode): JsonSchemaNode => ({ ...schema, [OPTIONAL_SCHEMA]: true }),
	Object: (props: Record<string, JsonSchemaNode>, opts?: Record<string, unknown>): JsonSchemaNode => {
		const properties: Record<string, JsonSchemaNode> = {};
		const required: string[] = [];
		for (const [k, raw] of Object.entries(props)) {
			if (!raw?.[OPTIONAL_SCHEMA]) required.push(k);
			const clean: JsonSchemaNode = { ...raw };
			delete clean[OPTIONAL_SCHEMA];
			properties[k] = clean;
		}
		const out: JsonSchemaNode = { ...(opts ?? {}), type: "object", properties };
		if (required.length > 0) out.required = required;
		return out;
	},
};

const MEDIA_NAMESPACE = {
	name: "android_media",
	aliases: ["media", "android", "studio", "browser"],
	description: "On-device Android tools: MediaStore gallery, Media3/HyperFrames Studio, built-in Chromium browser, and Shizuku shell.",
	instructions: [
		"File paths: workspace-relative (resolved against cwd), ~/..., absolute phone paths (/sdcard/...), and MediaStore content:// URIs all work (leading @ stripped).",
	].join("\n"),
};

// ----------------------------------------------------------------- Schemas ----

const MediaOutputSchema = Type.Object(
	{
		path: Type.Optional(Type.String()),
		hostPath: Type.Optional(Type.String()),
		bytes: Type.Optional(Type.Number()),
		count: Type.Optional(Type.Number()),
		items: Type.Optional(Type.Array(Type.Any())),
		frames: Type.Optional(Type.Array(Type.Any())),
		warnings: Type.Optional(Type.Array(Type.String())),
	},
	{ additionalProperties: true },
);

const StudioOutputSchema = Type.Object(
	{
		path: Type.Optional(Type.String()),
		outputPath: Type.Optional(Type.String()),
		hostPath: Type.Optional(Type.String()),
		bytes: Type.Optional(Type.Number()),
		sizeBytes: Type.Optional(Type.Number()),
		width: Type.Optional(Type.Number()),
		height: Type.Optional(Type.Number()),
		fps: Type.Optional(Type.Number()),
		durationMs: Type.Optional(Type.Number()),
		tier: Type.Optional(Type.String()),
		cacheHit: Type.Optional(Type.Boolean()),
		valid: Type.Optional(Type.Boolean()),
		verifyFrames: Type.Optional(Type.Array(Type.Any())),
		warnings: Type.Optional(Type.Array(Type.String())),
		issues: Type.Optional(Type.Array(Type.Any())),
	},
	{ additionalProperties: true },
);

const ShizukuOutputSchema = Type.Object(
	{
		ok: Type.Optional(Type.Boolean()),
		exitCode: Type.Optional(Type.Number()),
		stdout: Type.Optional(Type.String()),
		stderr: Type.Optional(Type.String()),
		timedOut: Type.Optional(Type.Boolean()),
		backend: Type.Optional(Type.String()),
		executionBackend: Type.Optional(Type.String()),
		fallbackActive: Type.Optional(Type.Boolean()),
		seLinuxContext: Type.Optional(Type.String()),
		packages: Type.Optional(Type.Array(Type.Any())),
		services: Type.Optional(Type.Array(Type.Any())),
		entries: Type.Optional(Type.Array(Type.Any())),
		granted: Type.Optional(Type.Boolean()),
		value: Type.Optional(Type.String()),
	},
	{ additionalProperties: true },
);

const WebOutputSchema = Type.Object(
	{
		sessionId: Type.Optional(Type.String()),
		url: Type.Optional(Type.String()),
		title: Type.Optional(Type.String()),
		headed: Type.Optional(Type.Boolean()),
		desktopMode: Type.Optional(Type.Boolean()),
		offline: Type.Optional(Type.Boolean()),
		completed: Type.Optional(Type.Boolean()),
		cancelled: Type.Optional(Type.Boolean()),
		timedOut: Type.Optional(Type.Boolean()),
		matched: Type.Optional(Type.Boolean()),
		annotated: Type.Optional(Type.Boolean()),
		downloaded: Type.Optional(Type.Boolean()),
		uploaded: Type.Optional(Type.Boolean()),
		dragged: Type.Optional(Type.Boolean()),
		openedTabId: Type.Optional(Type.String()),
		openedTabUrl: Type.Optional(Type.String()),
		filename: Type.Optional(Type.String()),
		contentUri: Type.Optional(Type.String()),
		publicDownloadUri: Type.Optional(Type.String()),
		elements: Type.Optional(Type.Array(Type.Any())),
		frames: Type.Optional(Type.Array(Type.Any())),
		downloads: Type.Optional(Type.Array(Type.Any())),
		newDownloads: Type.Optional(Type.Array(Type.Any())),
		routes: Type.Optional(Type.Array(Type.Any())),
		console: Type.Optional(Type.Array(Type.Any())),
		path: Type.Optional(Type.String()),
		hostPath: Type.Optional(Type.String()),
		bytes: Type.Optional(Type.Number()),
		width: Type.Optional(Type.Number()),
		height: Type.Optional(Type.Number()),
		viewportWidth: Type.Optional(Type.Number()),
		viewportHeight: Type.Optional(Type.Number()),
		coordScaleX: Type.Optional(Type.Number()),
		coordScaleY: Type.Optional(Type.Number()),
		warnings: Type.Optional(Type.Array(Type.String())),
	},
	{ additionalProperties: true },
);

const MediaLibraryParams = Type.Object(
	{
		action: StringEnum([
			"list",
			"albums",
			"inspect",
			"exif",
			"frames",
			"strip",
			"analyze_audio",
			"contact_sheet",
			"scene_cuts",
			"scan",
			"import",
			"save",
		] as const),
		source: Type.Optional(Type.String({ description: "path or content:// URI" })),
		sources: Type.Optional(Type.Array(Type.String(), { description: "batch inspect/frames/contact_sheet/analyze_audio" })),
		items: Type.Optional(Type.Array(Type.Record(Type.String(), Type.Any()), { description: "frames: [{source,timestampsMs?,exact?,maxWidth?}]" })),
		type: Type.Optional(StringEnum(["all", "video", "image", "audio"] as const)),
		query: Type.Optional(Type.String()),
		album: Type.Optional(Type.String()),
		limit: Type.Optional(Type.Number()),
		offset: Type.Optional(Type.Number()),
		sortBy: Type.Optional(StringEnum(["dateModified", "dateAdded", "dateTaken", "name", "size", "duration"] as const)),
		sortOrder: Type.Optional(StringEnum(["desc", "asc"] as const)),
		minDurationMs: Type.Optional(Type.Number({ description: "list: minimum media duration ms" })),
		maxDurationMs: Type.Optional(Type.Number({ description: "list: maximum media duration ms" })),
		minWidth: Type.Optional(Type.Number({ description: "list: minimum pixel width" })),
		afterSec: Type.Optional(Type.Number({ description: "list: modified after unix sec" })),
		beforeSec: Type.Optional(Type.Number({ description: "list: modified before unix sec" })),
		stripAll: Type.Optional(Type.Boolean({ description: "exif: strip GPS/device/XMP/JPEG COM" })),
		inPlace: Type.Optional(Type.Boolean({ description: "exif: overwrite source file in-place instead of writing exif_<name>" })),
		tags: Type.Optional(Type.Record(Type.String(), Type.Any(), { description: "exif map (UTF-8 via XMP, supports common/Chinese aliases); omit tags & stripAll to read EXIF" })),
		outputPath: Type.Optional(Type.String()),
		outputDir: Type.Optional(Type.String()),
		destPath: Type.Optional(Type.String()),
		displayName: Type.Optional(Type.String()),
		timestampsMs: Type.Optional(Type.Array(Type.Number())),
		strictTimestamps: Type.Optional(Type.Boolean()),
		failOnMissing: Type.Optional(Type.Boolean()),
		intervalMs: Type.Optional(Type.Number()),
		thumbnail: Type.Optional(Type.Boolean()),
		exact: Type.Optional(Type.Boolean()),
		async: Type.Optional(Type.Boolean()),
		maxWidth: Type.Optional(Type.Number()),
		format: Type.Optional(StringEnum(["jpg", "png", "webp"] as const)),
		quality: Type.Optional(Type.Number({ description: "1..100" })),
		inlineImage: Type.Optional(Type.Boolean()),
		buckets: Type.Optional(Type.Number({ description: "strip: 2..48 (def 12)" })),
		beatAligned: Type.Optional(Type.Boolean()),
		measureLuma: Type.Optional(Type.Boolean()),
		columns: Type.Optional(Type.Number()),
		rows: Type.Optional(Type.Number()),
		tileWidth: Type.Optional(Type.Number()),
		showTimestamps: Type.Optional(Type.Boolean()),
		framesPerSource: Type.Optional(Type.Number()),
		startMs: Type.Optional(Type.Number()),
		endMs: Type.Optional(Type.Number()),
		computeBeats: Type.Optional(Type.Boolean()),
		summary: Type.Optional(Type.Boolean({ description: "analyze_audio: compact (def true)" })),
		maxBeats: Type.Optional(Type.Number()),
		maxOnsets: Type.Optional(Type.Number()),
		speechDetectionMode: Type.Optional(StringEnum(["auto", "energy"] as const)),
		threshold: Type.Optional(Type.Number({ description: "scene_cuts 0.1..0.9 (def 0.36)" })),
		sampleIntervalMs: Type.Optional(Type.Number()),
		maxSamples: Type.Optional(Type.Number({ description: "scan/scene_cuts max returned samples (def 180)" })),
		minShotDurationMs: Type.Optional(Type.Number()),
		contactSheet: Type.Optional(Type.Boolean()),
		compact: Type.Optional(Type.Boolean({ description: "inspect(sources): compact probe rows" })),
		timeline: Type.Optional(Type.Boolean({ description: "analyze_audio: bounded LUFS/peak/clip/DC curve+anomalies" })),
		maxTimelinePoints: Type.Optional(Type.Number({ description: "analyze_audio(timeline): max curve points 16..1000 (def 120 summary / 240 full)" })),
		overwrite: Type.Optional(Type.Boolean({ description: "save: replace existing app-owned gallery entry with same displayName (def true)" })),
		stepMs: Type.Optional(Type.Any({ description: "scan: ms or 'everyFrame' (def 33)" })),
		region: Type.Optional(Type.Any({ description: "scan: 'full' or {x,y,w,h} normalized [0..1] or pixels" })),
		detectors: Type.Optional(Type.Array(StringEnum(["black", "freeze", "scene"] as const))),
		zThreshold: Type.Optional(Type.Number({ description: "scan: anomaly z-score (def 3.5)" })),
	},
	{ additionalProperties: true },
);

const StudioParams = Type.Object(
	{
		action: StringEnum(["check", "still", "preview", "render", "pdf", "cache_clear"] as const, {
			description: "check=validate+plan tier, still=single frame PNG/JPG, preview=fast 720p/24fps MP4, render=full hardware encode, pdf=vector PDF, cache_clear=clear segment LRU",
		}),
		html: Type.Optional(Type.String({ description: "Inline HyperFrames HTML document" })),
		htmlPath: Type.Optional(Type.String({ description: "Path to HyperFrames index.html or project directory" })),
		projectDir: Type.Optional(Type.String({ description: "HyperFrames project directory containing index.html" })),
		variables: Type.Optional(Type.Record(Type.String(), Type.Any(), { description: "Template variable substitutions for {{key}}" })),
		clips: Type.Optional(
			Type.Array(Type.Record(Type.String(), Type.Any()), {
				description: "Timeline JSON video/image clips [{source,inMs/startMs?,outMs/endMs?,durationMs?,speed?,muteAudio?,gain?}]",
			}),
		),
		audioTracks: Type.Optional(
			Type.Array(Type.Record(Type.String(), Type.Any()), {
				description: "Audio tracks [{source,startMs?,endMs?,timelineStartMs?,gain?,fadeInMs?,fadeOutMs?,loop?,autoDuck?,duckWindows?:[[startMs,endMs],...]}]",
			}),
		),
		width: Type.Optional(Type.Number()),
		height: Type.Optional(Type.Number()),
		fps: Type.Optional(Type.Number()),
		durationMs: Type.Optional(Type.Number()),
		timeMs: Type.Optional(Type.Number({ description: "still: single timestamp in ms (def 0)" })),
		timesMs: Type.Optional(
			Type.Array(Type.Number(), {
				description: "still: batch list of timestamps in ms captured in one warm WebView session",
			}),
		),
		quality: Type.Optional(Type.Any({ description: "render: 'fast'|'balanced'|'high'|'master'; still: 1..100" })),
		targetSizeMb: Type.Optional(Type.Number({ description: "Optional target output size in MB" })),
		videoMime: Type.Optional(StringEnum(["auto", "h264", "h265", "hevc", "av1", "vp8", "vp9"] as const)),
		bitrate: Type.Optional(Type.Number({ description: "Target video bitrate bps" })),
		container: Type.Optional(StringEnum(["mp4", "fmp4", "m4a", "aac", "ogg", "webm", "wav"] as const)),
		format: Type.Optional(StringEnum(["png", "jpg", "webp", "pdf"] as const)),
		sync: Type.Optional(Type.Boolean({ description: "render/preview: wait synchronously instead of returning a background jobId" })),
		verifyFrames: Type.Optional(Type.Any({ description: "In-pipeline self-check frames: count (1..6), true, or [ms,...]" })),
		useCache: Type.Optional(Type.Boolean({ description: "Reuse 180MB segment LRU cache (def true)" })),
		inlineImage: Type.Optional(Type.Boolean({ description: "Attach still or verifyFrames inline as ImageContent" })),
		outputPath: Type.Optional(Type.String()),
		outputDir: Type.Optional(Type.String({ description: "still(timesMs): output directory for batch frames" })),
		saveToGallery: Type.Optional(Type.Boolean()),
		overwrite: Type.Optional(Type.Boolean({ description: "saveToGallery: replace existing app-owned gallery entry with same name (def true)" })),
		album: Type.Optional(Type.String()),
		pageSize: Type.Optional(StringEnum(["a4", "letter", "legal", "a3", "a5"] as const)),
		landscape: Type.Optional(Type.Boolean()),
		marginMm: Type.Optional(Type.Number()),
	},
	{ additionalProperties: true },
);

const ShizukuParams = Type.Object({
	action: Type.Optional(
		StringEnum(
			["exec", "status", "packages", "prop", "settings", "appops", "permission", "services", "rebind", "unbind"] as const,
			{ description: "Operation (def exec)" },
		),
	),
	command: Type.Optional(Type.String({ description: "exec: shell command (ADB/root)" })),
	cwd: Type.Optional(Type.String({ description: "exec: working directory" })),
	stdin: Type.Optional(Type.String({ description: "exec: stdin payload" })),
	env: Type.Optional(Type.Record(Type.String(), Type.String(), { description: "exec: extra env vars" })),
	timeoutMs: Type.Optional(Type.Number({ description: "exec: timeout ms (def 30000)" })),
	maxOutputBytes: Type.Optional(Type.Number({ description: "exec: stdout/stderr byte cap" })),
	async: Type.Optional(Type.Boolean({ description: "exec: run as background job" })),
	filter: Type.Optional(Type.String({ description: "packages/services/settings list: substring filter" })),
	includeSystem: Type.Optional(Type.Boolean({ description: "packages: include system apps" })),
	limit: Type.Optional(Type.Number({ description: "packages/services/settings list: max results (def 100)" })),
	key: Type.Optional(Type.String({ description: "prop/settings: property or setting key" })),
	value: Type.Optional(Type.String({ description: "prop/settings put: value to write" })),
	op: Type.Optional(
		StringEnum(["get", "put", "delete", "list", "set", "reset", "grant", "revoke", "check"] as const, {
			description: "settings (get/put/delete/list), appops (get/set/reset), permission (grant/revoke/check)",
		}),
	),
	namespace: Type.Optional(
		StringEnum(["system", "secure", "global"] as const, { description: "settings: namespace" }),
	),
	packageName: Type.Optional(Type.String({ description: "appops/permission: target package (omit on permission check to query Shizuku server)" })),
	appOp: Type.Optional(Type.String({ description: "appops: op name (e.g. RUN_IN_BACKGROUND, SYSTEM_ALERT_WINDOW)" })),
	mode: Type.Optional(
		StringEnum(["allow", "ignore", "deny", "default", "foreground"] as const, { description: "appops set: target mode" }),
	),
	permission: Type.Optional(Type.String({ description: "permission: Android permission name (e.g. android.permission.DUMP)" })),
	service: Type.Optional(Type.String({ description: "services: specific binder service name to probe via ShizukuBinderWrapper (e.g. package, activity)" })),
});

const CookieEntrySpec = Type.Object({
	url: Type.String({ description: "Cookie origin URL" }),
	cookie: Type.String({ description: "Set-Cookie header string" }),
});

const FormFieldSpec = Type.Object({
	ref: Type.Optional(Type.String({ description: "Snapshot ref (e.g. 'e5')" })),
	selector: Type.Optional(Type.String({ description: "CSS selector (supports '>>>' for Shadow/iframe)" })),
	type: Type.Optional(StringEnum(["text", "select", "checkbox", "radio", "switch"] as const, { description: "Optional explicit field type" })),
	value: Type.Optional(Type.String({ description: "Text value or <select> option value" })),
	label: Type.Optional(Type.String({ description: "<select> visible option label" })),
	text: Type.Optional(Type.String({ description: "Alias for value or visible label" })),
	checked: Type.Optional(Type.Boolean({ description: "checkbox/radio/switch target checked state" })),
	clear: Type.Optional(Type.Boolean({ description: "Clear existing text before typing (def true)" })),
});

const BrowserStateSpec = Type.Object({
	origin: Type.Optional(Type.String({ description: "Origin URL" })),
	url: Type.Optional(Type.String({ description: "Page URL associated with cookies" })),
	cookies: Type.Optional(Type.Array(CookieEntrySpec, { description: "Cookies to import" })),
	localStorage: Type.Optional(Type.Record(Type.String(), Type.String(), { description: "localStorage entries" })),
	sessionStorage: Type.Optional(Type.Record(Type.String(), Type.String(), { description: "sessionStorage entries" })),
});

const WebBrowserParams = Type.Object({
	action: StringEnum(
		[
			"open",
			"snapshot",
			"click",
			"hover",
			"check",
			"uncheck",
			"type",
			"fill_form",
			"select",
			"press_key",
			"drag",
			"scroll",
			"wait",
			"back",
			"forward",
			"reload",
			"eval",
			"extract",
			"screenshot",
			"pdf",
			"download",
			"downloads",
			"upload",
			"handle_dialog",
			"network",
			"console",
			"cookies",
			"storage",
			"state",
			"route",
			"offline",
			"batch",
			"tab",
			"request_user",
			"sessions",
			"close",
		] as const,
		{
			description: "Browser action (snapshot returns compact ARIA ref tree e1/e2... across DOM, Shadow DOM, and same-origin iframes)",
		},
	),
	sessionId: Type.Optional(Type.String({ description: "Target tab ID (omit to use active tab)" })),
	url: Type.Optional(Type.String({ description: "open/download/cookies/request_user: target URL or local HTML path" })),
	headed: Type.Optional(Type.Boolean({ description: "open: request visible floating browser when on Chat screen" })),
	reason: Type.Optional(Type.String({ description: "request_user: short instruction shown to user (login/CAPTCHA/2FA)" })),
	html: Type.Optional(Type.String({ description: "open: inline HTML document" })),
	htmlPath: Type.Optional(Type.String({ description: "open: local HTML file path" })),
	script: Type.Optional(Type.String({ description: "eval: JS expression/body (awaits Promises; wakes immediately on navigation)" })),
	ref: Type.Optional(Type.String({ description: "click/hover/check/uncheck/type/select/press_key/drag/scroll/download/upload: snapshot element ref (e.g. 'e5')" })),
	selector: Type.Optional(Type.String({ description: "CSS selector (auto-searches same-origin iframes; supports '>>>' for Shadow/iframe)" })),
	targetRef: Type.Optional(Type.String({ description: "drag: destination element ref" })),
	targetSelector: Type.Optional(Type.String({ description: "drag: destination CSS selector" })),
	fromX: Type.Optional(Type.Number({ description: "drag: start X coordinate" })),
	fromY: Type.Optional(Type.Number({ description: "drag: start Y coordinate" })),
	toX: Type.Optional(Type.Number({ description: "drag: end X coordinate" })),
	toY: Type.Optional(Type.Number({ description: "drag: end Y coordinate" })),
	steps: Type.Optional(Type.Any({ description: "batch: array of up to 20 sub-action objects [{action, ...}]; drag: interpolated steps 4..40 (def 12)" })),
	bail: Type.Optional(Type.Boolean({ description: "batch: stop immediately on first failed step (def true)" })),
	tabAction: Type.Optional(StringEnum(["list", "new", "switch", "close"] as const, { description: "tab: list/new/switch/close browser tabs" })),
	targetSessionId: Type.Optional(Type.String({ description: "tab: target tab sessionId for switch/close" })),
	tabIndex: Type.Optional(Type.Number({ description: "tab: 0-based tab index for switch/close" })),
	fields: Type.Optional(Type.Array(FormFieldSpec, { description: "fill_form: batch list of fields to fill in a single atomic call" })),
	text: Type.Optional(Type.String({ description: "type: input text (supports inputs & contenteditable editors); select: visible label" })),
	slowly: Type.Optional(Type.Boolean({ description: "type: type char-by-char with real key/input events for autocomplete/rich editors" })),
	value: Type.Optional(Type.String({ description: "select/storage: option value or storage item value" })),
	label: Type.Optional(Type.String({ description: "select: visible option label" })),
	key: Type.Optional(Type.String({ description: "press_key: key or chord (Enter, Escape, Tab, Shift+Enter, Control+a, Meta+k, Alt+ArrowLeft, F5); storage: item key" })),
	nativeKey: Type.Optional(Type.Boolean({ description: "press_key: dispatch real Android KeyEvent (isTrusted=true, def true)" })),
	submit: Type.Optional(Type.Boolean({ description: "type/fill_form: press Enter / submit form after filling" })),
	doubleClick: Type.Optional(Type.Boolean({ description: "click: dispatch double-click" })),
	force: Type.Optional(Type.Boolean({ description: "click: bypass occlusion hit-test guard" })),
	x: Type.Optional(Type.Number({ description: "click/scroll: X coordinate (viewport CSS px, or screenshot px if coordSpace='image')" })),
	y: Type.Optional(Type.Number({ description: "click/scroll: Y coordinate (viewport CSS px, or screenshot px if coordSpace='image')" })),
	coordSpace: Type.Optional(
		StringEnum(["viewport", "image"] as const, {
			description: "click/drag: coordinate unit — 'viewport' CSS px (def) or 'image' px from last screenshot",
		}),
	),
	nativeTouch: Type.Optional(Type.Boolean({ description: "click/drag: dispatch real Android MotionEvent touch (auto-used for cross-origin iframes)" })),
	deltaX: Type.Optional(Type.Number({ description: "scroll: relative horizontal px (scrolls inner container if ref/selector given)" })),
	deltaY: Type.Optional(Type.Number({ description: "scroll: relative vertical px (scrolls inner container if ref/selector given)" })),
	position: Type.Optional(StringEnum(["top", "bottom"] as const, { description: "scroll: jump to top or bottom" })),
	file: Type.Optional(Type.String({ description: "upload: single local file path to attach" })),
	files: Type.Optional(Type.Array(Type.String(), { description: "upload: one or more local file paths to attach" })),
	saveToPublicDownload: Type.Optional(Type.Boolean({ description: "download: also mirror downloaded file to public /sdcard/Download (primary copy always goes to workspace/downloads)" })),
	downloadAction: Type.Optional(StringEnum(["list", "cancel", "export", "clear"] as const, { description: "downloads: list (def), cancel active download, export completed download to phone Download, or clear log" })),
	downloadId: Type.Optional(Type.String({ description: "downloads: target dl_... ID for cancel/export" })),
	waitForLatest: Type.Optional(Type.Boolean({ description: "downloads: wait for latest in-flight download to finish before returning" })),
	dialogAction: Type.Optional(StringEnum(["accept", "dismiss"] as const, { description: "handle_dialog: accept or dismiss next JS alert/confirm/prompt/beforeunload" })),
	promptText: Type.Optional(Type.String({ description: "handle_dialog: reply text for window.prompt()" })),
	persistent: Type.Optional(Type.Boolean({ description: "handle_dialog: keep policy active for multiple dialogs (def false = one-shot)" })),
	storageType: Type.Optional(StringEnum(["local", "session"] as const, { description: "storage: localStorage (def) or sessionStorage" })),
	storageAction: Type.Optional(StringEnum(["get", "set", "remove", "clear"] as const, { description: "storage: operation" })),
	entries: Type.Optional(Type.Record(Type.String(), Type.String(), { description: "storage(set): batch key/value pairs" })),
	stateAction: Type.Optional(StringEnum(["export", "import"] as const, { description: "state: export or import multi-origin cookies + localStorage + sessionStorage" })),
	statePath: Type.Optional(Type.String({ description: "state: workspace JSON file path to save or load auth state" })),
	origins: Type.Optional(Type.Array(Type.String(), { description: "state(export): extra origin URLs to include in multi-origin cookie export" })),
	state: Type.Optional(BrowserStateSpec),
	routeAction: Type.Optional(StringEnum(["add", "remove", "list", "clear"] as const, { description: "route: manage network mock/abort rules" })),
	routeId: Type.Optional(Type.String({ description: "route(remove): rule ID to remove" })),
	pattern: Type.Optional(Type.String({ description: "route: URL substring, glob with '*', or 're:<regex>'" })),
	method: Type.Optional(Type.String({ description: "route: optional HTTP method filter (GET, POST, etc.)" })),
	status: Type.Optional(Type.Number({ description: "route(add): mocked HTTP status code (def 200)" })),
	contentType: Type.Optional(Type.String({ description: "route(add): mocked Content-Type (def application/json)" })),
	body: Type.Optional(Type.String({ description: "route(add): mocked response body string" })),
	abort: Type.Optional(Type.Boolean({ description: "route(add): abort matching requests instead of mocking" })),
	level: Type.Optional(StringEnum(["all", "log", "tip", "warning", "error", "debug"] as const, { description: "console: minimum/exact log level filter" })),
	offline: Type.Optional(Type.Boolean({ description: "offline: true to simulate offline mode, false to restore network" })),
	stealth: Type.Optional(Type.Boolean({ description: "open: apply hardened stealth patches at document_start (def true)" })),
	ignoreHttpsErrors: Type.Optional(Type.Boolean({ description: "open: allow self-signed HTTPS certs on non-local hosts (localhost/LAN auto-allowed)" })),
	waitForSelector: Type.Optional(Type.String({ description: "open/wait: wait until CSS selector appears (pierces Shadow DOM & same-origin iframes)" })),
	waitForSelectorGone: Type.Optional(Type.String({ description: "wait: wait until CSS selector disappears or hides" })),
	waitForText: Type.Optional(Type.String({ description: "wait: wait until page or iframe text contains string" })),
	waitForTextGone: Type.Optional(Type.String({ description: "wait: wait until text disappears from page" })),
	waitForUrl: Type.Optional(Type.String({ description: "wait: wait until URL contains string" })),
	networkIdleMs: Type.Optional(Type.Number({ description: "wait: wait until loaded and network quiet for N ms" })),
	waitMs: Type.Optional(Type.Number({ description: "Extra settle delay ms after action" })),
	timeoutMs: Type.Optional(Type.Number({ description: "Timeout ms (eval def 20000; wait def 10000; download def 60000 max 300000; request_user def 180000)" })),
	width: Type.Optional(Type.Number({ description: "open: viewport width px (def 1280)" })),
	height: Type.Optional(Type.Number({ description: "open: viewport height px (def 800)" })),
	hardware: Type.Optional(Type.Boolean({ description: "open: hardware VirtualDisplay rendering (def true)" })),
	isolatedProfile: Type.Optional(Type.Boolean({ description: "open: ephemeral cookie/storage profile instead of shared login profile" })),
	blockMedia: Type.Optional(Type.Boolean({ description: "open: block image/font/video subresources" })),
	blockUrls: Type.Optional(Type.Array(Type.String(), { description: "open: URL substrings to block" })),
	darkMode: Type.Optional(Type.Boolean({ description: "open: algorithmic dark mode" })),
	initScript: Type.Optional(Type.String({ description: "open: JS injected at document_start" })),
	annotate: Type.Optional(Type.Boolean({ description: "screenshot: overlay Set-of-Mark [e1] element badges + return tree" })),
	scope: Type.Optional(StringEnum(["auto", "all", "viewport"] as const, { description: "snapshot: auto (active modal if open, def), all (full page), or viewport" })),
	query: Type.Optional(Type.String({ description: "snapshot: case-insensitive keyword filter on interactive elements" })),
	role: Type.Optional(Type.String({ description: "snapshot: filter elements by ARIA role (e.g. button, link, textbox)" })),
	includeOccluded: Type.Optional(Type.Boolean({ description: "snapshot: include elements occluded by overlays/modals (def false)" })),
	diff: Type.Optional(Type.Boolean({ description: "snapshot: return only +/- tree changes since previous snapshot" })),
	includeText: Type.Optional(Type.Boolean({ description: "snapshot: include visible text excerpt (def true; false when diff=true)" })),
	viewportOnly: Type.Optional(Type.Boolean({ description: "snapshot: shorthand for scope='viewport'" })),
	maxElements: Type.Optional(Type.Number({ description: "snapshot/annotate: max interactive elements (def 150)" })),
	maxChars: Type.Optional(Type.Number({ description: "snapshot: max page text chars (def 4000)" })),
	fullPage: Type.Optional(Type.Boolean({ description: "screenshot: capture stitched full-page image" })),
	maxHeight: Type.Optional(Type.Number({ description: "screenshot(fullPage): max height px" })),
	headers: Type.Optional(Type.Record(Type.String(), Type.String(), { description: "open/route: extra HTTP headers (also inherited by authenticated downloads)" })),
	userAgent: Type.Optional(Type.String({ description: "open: def desktop Chrome; 'mobile' for clean Mobile Chrome; or custom UA" })),
	includeHtml: Type.Optional(Type.Boolean({ description: "extract: include outerHTML" })),
	maxLinks: Type.Optional(Type.Number({ description: "extract: max extracted links (def 200)" })),
	filter: Type.Optional(Type.String({ description: "network/console: substring filter" })),
	requestId: Type.Optional(Type.String({ description: "network: inspect full headers, requestBody, and up to 64KB response body of a req_N entry" })),
	includeBodies: Type.Optional(Type.Boolean({ description: "network: include inline response bodies in list output (def false; prefer requestId)" })),
	clear: Type.Optional(Type.Boolean({ description: "type: clear before typing (def true); network/console/cookies/downloads/handle_dialog/route/storage: clear entries" })),
	limit: Type.Optional(Type.Number({ description: "network/console/downloads: max returned items" })),
	set: Type.Optional(Type.Array(CookieEntrySpec, { description: "cookies: cookies to set" })),
	cookies: Type.Optional(
		Type.Object(
			{
				set: Type.Optional(Type.Array(CookieEntrySpec)),
				clear: Type.Optional(Type.Boolean()),
			},
			{ description: "open/cookies: batch set or clear cookies" },
		),
	),
	format: Type.Optional(StringEnum(["png", "jpg", "webp"] as const, { description: "screenshot: image format (def png)" })),
	quality: Type.Optional(Type.Number({ description: "screenshot: 1..100" })),
	pageSize: Type.Optional(StringEnum(["a4", "letter", "legal", "a3", "a5"] as const, { description: "pdf: paper size (def a4)" })),
	pageWidthPt: Type.Optional(Type.Number({ description: "pdf: custom width pt" })),
	pageHeightPt: Type.Optional(Type.Number({ description: "pdf: custom height pt" })),
	landscape: Type.Optional(Type.Boolean({ description: "pdf: landscape orientation" })),
	marginMm: Type.Optional(Type.Number({ description: "pdf: margin mm" })),
	maxPages: Type.Optional(Type.Number({ description: "pdf: max page count" })),
	inlineImage: Type.Optional(Type.Boolean({ description: "screenshot: attach image directly in tool response" })),
	outputPath: Type.Optional(Type.String({ description: "screenshot/pdf/download/state: custom save path" })),
});

// ------------------------------------------------------------ Tool Helpers ----

function formatJsonResult(data: unknown): { text: string; truncated: boolean } {
	const compact = JSON.stringify(data) ?? "null";
	if (Buffer.byteLength(compact, "utf8") <= DEFAULT_MAX_BYTES) {
		return { text: compact, truncated: false };
	}
	const pretty = JSON.stringify(data, null, 2) ?? compact;
	const t = truncateHead(pretty, { maxLines: DEFAULT_MAX_LINES, maxBytes: DEFAULT_MAX_BYTES });
	let content = t.content;
	if (!content && pretty.length > 0) {
		const buf = Buffer.from(pretty, "utf8");
		content = buf.subarray(0, Math.min(buf.length, DEFAULT_MAX_BYTES)).toString("utf8");
	}
	if (!t.truncated) return { text: content, truncated: false };
	const notice = `\n[output truncated: showing ${t.outputBytes || Buffer.byteLength(content, "utf8")} of ${t.totalBytes} bytes (${t.outputLines}/${t.totalLines} lines). Use smaller limit/offset, summary=true (analyze_audio), or inspect the saved file directly.]`;
	return { text: `${content}${notice}`, truncated: true };
}

function withRequestCwd(body: Record<string, unknown>, ctx?: { cwd?: string }): Record<string, unknown> {
	if (typeof body.cwd === "string" && body.cwd.trim().length > 0) return body;
	const cwd = (typeof ctx?.cwd === "string" && ctx.cwd.trim().length > 0 ? ctx.cwd.trim() : "") || process.cwd();
	return cwd ? { ...body, cwd } : body;
}

async function collectInlineImages(
	paths: Array<string | undefined>,
	maxCount = 4,
): Promise<{ images: InlineImageContent[]; skipReasons: string[] }> {
	const images: InlineImageContent[] = [];
	const skipReasons: string[] = [];
	for (const p of paths.slice(0, maxCount)) {
		const res = await loadInlineImageWithReason(p);
		if (res.image) images.push(res.image);
		else if (res.skipReason) skipReasons.push(res.skipReason);
	}
	return { images, skipReasons };
}

function withInlineSkipWarnings(
	payload: Record<string, unknown>,
	skipReasons: string[],
): Record<string, unknown> {
	if (skipReasons.length === 0) return payload;
	const existing = Array.isArray(payload.warnings) ? (payload.warnings as unknown[]) : [];
	return {
		...payload,
		warnings: [...existing, ...skipReasons.map((r) => `inlineImage skipped: ${r}`)],
	};
}

function stripAtPrefix(value: unknown): unknown {
	if (typeof value === "string" && value.startsWith("@")) return value.slice(1).trim();
	return value;
}

function normalizePathFields(obj: Record<string, unknown>, keys: string[]): Record<string, unknown> {
	const next: Record<string, unknown> = { ...obj };
	for (const k of keys) {
		if (k in next) next[k] = stripAtPrefix(next[k]);
	}
	return next;
}

function textComponent(lines: string[]) {
	return {
		render: (width: number) => {
			if (width <= 0) return lines;
			return lines.flatMap((l) => l.split("\n"));
		},
		invalidate: () => {},
	};
}

function renderResultWithExpand(
	summary: string,
	result: { content?: Array<{ type: string; text?: string }> },
	opts: { expanded?: boolean; isPartial?: boolean } | undefined,
	theme: { fg: (color: "muted" | "toolOutput", text: string) => string },
) {
	if (!opts?.expanded || opts?.isPartial) return textComponent([summary]);
	const firstText = result.content?.find((c) => c.type === "text" && typeof c.text === "string")?.text;
	if (!firstText) return textComponent([summary]);
	const rawLines = firstText.split("\n");
	const limit = 24;
	const shown = rawLines.slice(0, limit).map((l) => theme.fg("toolOutput", l));
	if (rawLines.length > limit) {
		shown.push(theme.fg("muted", `… (${rawLines.length - limit} more lines)`));
	}
	return textComponent([summary, ...shown]);
}

function formatBytesShort(bytes: unknown): string {
	const n = typeof bytes === "number" ? bytes : 0;
	if (n <= 0) return "";
	if (n < 1024) return `${n}B`;
	if (n < 1024 * 1024) return `${(n / 1024).toFixed(1)}KB`;
	return `${(n / (1024 * 1024)).toFixed(1)}MB`;
}

function buildResultWithImages(
	payload: Record<string, unknown>,
	images: InlineImageContent[],
) {
	const content: Array<{ type: "text"; text: string } | InlineImageContent> = [
		{ type: "text", text: formatJsonResult(payload).text },
		...images,
	];
	return {
		content,
		details: payload,
		structuredContent: payload as never,
	};
}

type CapabilityId = "media_library" | "video_engine" | "gpu_renderer" | "shizuku_shell";

interface ManagedTool {
	name: string;
	capabilities: CapabilityId[];
}

const DIRECT_TOOLS: ManagedTool[] = [
	{ name: "media_library", capabilities: ["media_library"] },
	{ name: "studio", capabilities: ["video_engine"] },
	{ name: "web_browser", capabilities: ["gpu_renderer"] },
	{ name: "android_shizuku", capabilities: ["shizuku_shell"] },
];

const DIRECT_NAMES = new Set(DIRECT_TOOLS.map((t) => t.name));

async function usableCapabilitySet(): Promise<Set<string> | null> {
	const health = await bridgeHealth();
	if (!health) return null;
	return new Set(health.capabilities.filter((c) => c.usable).map((c) => c.id));
}

// --------------------------------------------------------------- Extension ----

export default async function (pi: ExtensionAPI) {
	const initial = (await loadInitialUsableCapabilities()) ?? (await usableCapabilitySet()) ?? new Set<string>();
	let lastKnownUsable = new Set<string>(initial);

	// Expose explicit capability-bound SKILL.md paths via resources_discover (zero recursive PRoot crawl).
	// DeviceBridgeController computes the exact skill list from active capabilities:
	//   video_engine -> 5 media/HyperFrames skills; media_library only -> android-media; Shizuku/browser only -> 0.
	pi.on("resources_discover", async () => {
		const skillPaths = await loadCurrentSkillPaths();
		return skillPaths.length > 0 ? { skillPaths } : undefined;
	});

	pi.registerTool({
		name: "media_library",
		label: "Media Library",
		description: "Browse Android gallery/albums (with SQL duration/width/date filters), inspect media/EXIF/XMP (single or batch sources[]), edit/strip EXIF, extract frames (video & image)/strips/contact sheets, detect scene cuts, GPU scan anomalies, analyze BS.1770-5 LUFS/BPM, import, or save.",
		promptSnippet: "Browse gallery, batch inspect media/EXIF, extract frames/strips/contact sheets, detect cuts/anomalies, analyze LUFS/BPM, import or save",
		promptGuidelines: [
			"Use media_library(action=\"list\", type=\"video\", minDurationMs=...) to find clips, inspect/analyze_audio to probe specs, and pass inlineImage=true on frames/strip/contact_sheet/scene_cuts to visually inspect frames.",
		],
		namespace: MEDIA_NAMESPACE,
		exposure: "direct",
		defaultActive: initial.has("media_library"),
		annotations: { readOnlyHint: false, destructiveHint: false, openWorldHint: false },
		parameters: MediaLibraryParams,
		outputSchema: MediaOutputSchema,
		prepareArguments(raw) {
			if (!raw || typeof raw !== "object") return raw as Static<typeof MediaLibraryParams>;
			const obj = normalizePathFields(raw as Record<string, unknown>, ["source", "uri", "path", "destPath", "outputPath", "outputDir"]);
			if (Array.isArray(obj.sources)) {
				obj.sources = obj.sources.map((s) => stripAtPrefix(s));
			}
			if (Array.isArray(obj.items)) {
				obj.items = obj.items.map((it) =>
					it && typeof it === "object" ? normalizePathFields(it as Record<string, unknown>, ["source", "uri", "path"]) : it,
				);
			}
			if (obj.action === "find") obj.action = "list";
			if (obj.action === "probe" || obj.action === "batch_inspect" || obj.action === "batchInspect") obj.action = "inspect";
			if (obj.action === "list_albums") obj.action = "albums";
			if (obj.action === "probeBatch" || obj.action === "probe_batch") {
				obj.action = "inspect";
				if (obj.compact === undefined) obj.compact = true;
			}
			if (obj.action === "audioScan" || obj.action === "audio_scan") {
				obj.action = "analyze_audio";
				obj.timeline = true;
			}
			if (obj.action === "timeline_strip" || obj.action === "timelineStrip") obj.action = "strip";
			if (obj.action === "strip_exif" || obj.action === "stripExif") {
				obj.action = "exif";
				obj.stripAll = true;
			}
			if (obj.action === "analyzeAudio" || obj.action === "audio_analyze") obj.action = "analyze_audio";
			if (obj.action === "contactSheet") obj.action = "contact_sheet";
			if (obj.action === "sceneCuts") obj.action = "scene_cuts";
			if (obj.action === "scene_cuts" && obj.inlineImage === true && obj.contactSheet === undefined) {
				obj.contactSheet = true;
			}
			if (typeof obj.format === "string" && obj.format.toLowerCase() === "jpeg") obj.format = "jpg";
			const unifiedSource =
				(typeof obj.source === "string" && obj.source.trim()) ||
				(typeof obj.path === "string" && obj.path.trim()) ||
				(typeof obj.uri === "string" && obj.uri.trim()) ||
				"";
			if (unifiedSource) {
				if (!obj.source) obj.source = unifiedSource;
				if (obj.action === "import" && !obj.uri) obj.uri = unifiedSource;
				if (obj.action === "save" && !obj.path) obj.path = unifiedSource;
			}
			return obj as Static<typeof MediaLibraryParams>;
		},
		renderCall(args, theme) {
			const action = typeof args?.action === "string" ? args.action : "…";
			const batchTag = Array.isArray(args?.items) && args.items.length > 0
				? `${args.items.length} item(s)`
				: Array.isArray(args?.sources) && args.sources.length > 0
					? `${args.sources.length} source(s)`
					: null;
			const target = batchTag ?? args?.source ?? args?.path ?? args?.uri ?? args?.query ?? args?.album ?? args?.type ?? "";
			const line = `${theme.bold("media_library")} ${theme.fg("accent", action)}${target ? ` ${theme.fg("muted", String(target).slice(0, 60))}` : ""}`;
			return textComponent([line]);
		},
		renderResult(result, opts, theme) {
			const d = (result.details ?? {}) as Record<string, unknown>;
			let summary = theme.fg("muted", "ok");
			if (typeof d.integratedLufs === "number") {
				const lufs = `${d.integratedLufs.toFixed(1)} LUFS`;
				const tp = typeof d.truePeakDbtp === "number" ? ` · ${d.truePeakDbtp.toFixed(1)} dBTP` : "";
				const bpm = typeof d.bpm === "number" && d.bpm > 0 ? ` · ${d.bpm} BPM` : "";
				const musicTag = d.hasSpeechOverMusic
					? ` · speech+music (${Array.isArray(d.speechRanges) ? d.speechRanges.length : 0})`
					: d.isLikelyMusic
						? " · music"
						: Array.isArray(d.speechRanges)
							? ` · ${d.speechRanges.length} speech`
							: "";
				summary = theme.fg("success", `${lufs}${tp}${bpm}${musicTag}`);
			} else if (Array.isArray(d.shots)) {
				const cuts = typeof d.cutCount === "number" ? d.cutCount : Math.max(0, d.shots.length - 1);
				const sheet = d.path ? ` → ${d.path}` : "";
				summary = theme.fg("success", `${d.shots.length} shot(s) (${cuts} cut(s))${sheet}`);
			} else if (d.mode === "batch" && Array.isArray(d.items) && d.path) {
				summary = theme.fg("success", `${d.columns ?? "?"}x${d.rows ?? "?"} batch sheet (${d.items.length} items) → ${d.path}`);
			} else if (d.mode === "batch" && typeof d.succeeded === "number" && Array.isArray(d.items)) {
				const first = d.items[0] as Record<string, unknown> | undefined;
				const verb = first && typeof first.integratedLufs === "number" ? "Analyzed" : "Inspected";
				summary = theme.fg("success", `${verb} ${d.succeeded}/${d.items.length} item(s)`);
			} else if (Array.isArray(d.tiles) && d.path) {
				summary = theme.fg("success", `${d.columns ?? "?"}x${d.rows ?? "?"} ${d.beatAligned ? "beat strip" : "strip"} → ${d.path}`);
			} else if (Array.isArray(d.frames)) {
				summary = theme.fg("success", `Extracted ${d.frames.length} frame(s)` + (d.extractor ? ` (${d.extractor})` : ""));
			} else if (Array.isArray(d.items)) {
				summary = theme.fg("muted", `${d.items.length} media item(s)` + (d.partialAccess ? " [partial access]" : ""));
			} else if (Array.isArray(d.albums)) {
				summary = theme.fg("muted", `${d.albums.length} album(s)`);
			} else if (d.displayName && d.location) {
				summary = theme.fg("success", `${d.replaced ? "Replaced" : "Saved"} ${d.displayName} → ${d.location}`);
			} else if (d.path) {
				summary = theme.fg("success", `${d.path} ${formatBytesShort(d.bytes)}`.trim());
			} else if (d.kind) {
				const dim = d.width && d.height ? ` ${d.width}x${d.height}` : "";
				const dur = typeof d.durationMs === "number" && d.durationMs > 0 ? ` ${(d.durationMs / 1000).toFixed(1)}s` : "";
				summary = theme.fg("muted", `${d.kind}${dim}${dur}${d.isHdr ? " HDR" : ""}`);
			} else if (typeof d.stage === "string") {
				summary = theme.fg("muted", `${d.stage} ${d.progress ?? 0}%`);
			}
			return renderResultWithExpand(summary, result, opts, theme);
		},
		async execute(_toolCallId, params: Static<typeof MediaLibraryParams>, signal, onUpdate, ctx) {
			const endpointMap: Record<string, string> = {
				list: "/app/media/list",
				albums: "/app/media/albums",
				inspect: "/app/media/inspect",
				exif: "/app/media/exif",
				frames: "/app/media/frames",
				strip: "/app/media/strip",
				import: "/app/media/import",
				save: "/app/media/save",
				analyze_audio: "/app/media/analyze_audio",
				contact_sheet: "/app/media/contact_sheet",
				scene_cuts: "/app/media/scene_cuts",
				scan: "/app/media/scan",
			};
			const endpoint = endpointMap[params.action];
			if (!endpoint) throw new Error(`Unsupported media_library action: ${String(params.action)}`);
			const supportsAsync = params.action === "frames" || params.action === "save";
			const rawRes = await bridgeCall<Record<string, unknown>>(
				endpoint,
				withRequestCwd(params as unknown as Record<string, unknown>, ctx),
				signal,
				supportsAsync && params.async ? 30_000 : 180_000,
			);
			let payload = rawRes;
			if ((params.action === "frames" || params.action === "save") && typeof rawRes.jobId === "string" && typeof rawRes.status === "string") {
				const label = params.action === "save" ? "Gallery save" : "Frames";
				try {
					const done = await waitForJob(rawRes.jobId, {
						signal,
						onProgress: (st) => {
							ctx?.ui?.setStatus("android_media", `${label}: ${st.progress}% (${st.stage})`);
							onUpdate?.({
								content: [{ type: "text", text: `${label} (${st.stage}): ${st.progress}%` }],
								details: st as unknown as Record<string, unknown>,
							});
						},
					});
					payload = done.output ?? (done as unknown as Record<string, unknown>);
				} finally {
					ctx?.ui?.setStatus("android_media", undefined);
				}
			}
			const images: InlineImageContent[] = [];
			if (params.inlineImage) {
				const candidatePaths: Array<string | undefined> = [];
				if (params.action === "frames" && Array.isArray(payload.frames)) {
					for (const entry of (payload.frames as Array<Record<string, unknown>>).slice(0, 4)) {
						candidatePaths.push(typeof entry.path === "string" ? entry.path : undefined);
					}
				} else if (
					(params.action === "strip" || params.action === "contact_sheet" || params.action === "scene_cuts") &&
					typeof payload.path === "string"
				) {
					candidatePaths.push(payload.path);
				}
				if (candidatePaths.length > 0) {
					const loaded = await collectInlineImages(candidatePaths, 4);
					images.push(...loaded.images);
					payload = withInlineSkipWarnings(payload, loaded.skipReasons);
				}
			}
			return buildResultWithImages(payload, images);
		},
	});

	pi.registerTool({
		name: "studio",
		label: "Media Studio",
		description: "3-tier Media3 hardware video/audio pipeline + HyperFrames HTML/CSS/SVG/WebGL renderer (check, still, preview, render, pdf, cache_clear).",
		promptSnippet: "Validate, preview, or hardware-render Media3 video/audio timelines and HyperFrames HTML/CSS/SVG/WebGL compositions",
		promptGuidelines: [
			"Use studio with clips/audioTracks for lossless trims, concats, speed changes, and audio mixing; build motion graphics/titles in HyperFrames HTML/CSS/SVG (offline `pimedia` CLI available on PATH).",
			"Use studio(action=\"check\") before rendering to verify specs and tier, and use action=\"still\" or verifyFrames=3 with inlineImage=true to visually check output.",
		],
		namespace: MEDIA_NAMESPACE,
		exposure: "direct",
		executionMode: "sequential",
		defaultActive: initial.has("video_engine"),
		annotations: { readOnlyHint: false, destructiveHint: false, openWorldHint: false },
		parameters: StudioParams,
		outputSchema: StudioOutputSchema,
		prepareArguments(raw) {
			if (!raw || typeof raw !== "object") return raw as Static<typeof StudioParams>;
			const obj = normalizePathFields(raw as Record<string, unknown>, ["htmlPath", "projectDir", "outputPath", "outputDir"]);
			if (!obj.action) obj.action = "render";
			if (obj.action === "video") obj.action = "render";
			if (obj.action === "validate") obj.action = "check";
			if (obj.action === "snapshot") obj.action = "still";
			if (Array.isArray(obj.clips)) {
				obj.clips = obj.clips.map((c) =>
					c && typeof c === "object" ? normalizePathFields(c as Record<string, unknown>, ["source", "src", "path"]) : c,
				);
			}
			if (Array.isArray(obj.audioTracks)) {
				obj.audioTracks = obj.audioTracks.map((t) =>
					t && typeof t === "object" ? normalizePathFields(t as Record<string, unknown>, ["source", "src", "path"]) : t,
				);
			}
			return obj as Static<typeof StudioParams>;
		},
		renderCall(args, theme) {
			const action = typeof args?.action === "string" ? args.action : "render";
			const target = args?.htmlPath
				?? args?.projectDir
				?? (Array.isArray(args?.clips) && args.clips.length > 0 ? `${args.clips.length} clip(s)` : args?.html ? "(inline html)" : "");
			const out = args?.outputPath ? ` → ${args.outputPath}` : "";
			return textComponent([`${theme.bold("studio")} ${theme.fg("accent", action)}${target ? ` ${theme.fg("muted", String(target).slice(0, 56))}` : ""}${theme.fg("muted", out)}`]);
		},
		renderResult(result, opts, theme) {
			const d = (result.details ?? {}) as Record<string, unknown>;
			let summary = theme.fg("muted", typeof d.stage === "string" ? `${d.stage} ${d.progress ?? 0}%` : "ok");
			if (typeof d.valid === "boolean") {
				const tier = typeof d.tier === "string" ? ` · ${d.tier}` : "";
				const dur = typeof d.durationMs === "number" ? ` · ${(d.durationMs / 1000).toFixed(1)}s` : "";
				summary = d.valid
					? theme.fg("success", `Check OK (${d.width ?? "?"}x${d.height ?? "?"}${dur}${tier})`)
					: theme.fg("warning", `Check failed${tier}`);
			} else if (d.cleared === true) {
				summary = theme.fg("success", `Cleared cache (${formatBytesShort(d.freedBytes) || "0B"})`);
			} else if (Array.isArray(d.frames) && typeof d.count === "number") {
				const dim = d.width && d.height ? `${d.width}x${d.height} ` : "";
				const dir = typeof d.outputDir === "string" ? ` → ${d.outputDir}` : "";
				summary = theme.fg("success", `${d.count} still(s) ${dim}${dir}`.trim());
			} else if (d.path || d.outputPath) {
				const out = String(d.path ?? d.outputPath);
				const tier = typeof d.tier === "string" ? `${d.tier} ` : "";
				const hit = d.cacheHit === true ? "[cache] " : "";
				const dim = d.width && d.height ? `${d.width}x${d.height} ` : "";
				const size = formatBytesShort(d.bytes ?? d.sizeBytes);
				summary = theme.fg("success", `${hit}${tier}${dim}${size} → ${out}`.trim());
			}
			return renderResultWithExpand(summary, result, opts, theme);
		},
		async execute(_toolCallId, params: Static<typeof StudioParams>, signal, onUpdate, ctx) {
			const action = params.action ?? "render";
			const endpointMap: Record<string, string> = {
				check: "/app/studio/check",
				still: "/app/studio/still",
				preview: "/app/studio/preview",
				render: "/app/studio/render",
				pdf: "/app/studio/pdf",
				cache_clear: "/app/studio/cache_clear",
			};
			const endpoint = endpointMap[action];
			if (!endpoint) throw new Error(`Unsupported studio action: ${String(action)}`);

			const batchCount = Array.isArray(params.timesMs) ? params.timesMs.length : 0;
			const reqTimeoutMs = params.sync === true
				? computeRenderMaxWaitMs(params.durationMs)
				: action === "still"
					? Math.min(300_000, 60_000 + batchCount * 8_000)
					: action === "pdf"
						? 60_000
						: 30_000;
			const started = await bridgeCall<Record<string, unknown>>(
				endpoint,
				withRequestCwd(params as unknown as Record<string, unknown>, ctx),
				signal,
				reqTimeoutMs,
			);

			let payload = started;
			if (typeof started.jobId === "string" && (started.status === "queued" || started.status === "running")) {
				try {
					const done = await waitForJob(started.jobId, {
						signal,
						maxWaitMs: computeRenderMaxWaitMs(params.durationMs),
						onProgress: (st) => {
							ctx?.ui?.setStatus("android_media", `Studio ${st.stage}: ${st.progress}%`);
							onUpdate?.({
								content: [{ type: "text", text: `Studio ${st.stage}: ${st.progress}%` }],
								details: st as unknown as Record<string, unknown>,
							});
						},
					});
					payload = done.output ?? (done as unknown as Record<string, unknown>);
				} finally {
					ctx?.ui?.setStatus("android_media", undefined);
				}
			} else if (started.status === "failed" || started.status === "cancelled") {
				const errMsg = typeof started.error === "string" && started.error
					? started.error
					: `Studio job ${String(started.status)}`;
				throw new Error(errMsg);
			}

			const images: InlineImageContent[] = [];
			if (params.inlineImage) {
				const candidatePaths: Array<string | undefined> = [];
				if (action === "still") {
					if (Array.isArray(payload.frames)) {
						for (const f of (payload.frames as Array<Record<string, unknown>>).slice(0, 4)) {
							const fp = typeof f?.path === "string" ? f.path : typeof f?.outputPath === "string" ? f.outputPath : undefined;
							if (fp) candidatePaths.push(fp);
						}
					} else {
						const p = typeof payload.path === "string" ? payload.path : typeof payload.outputPath === "string" ? payload.outputPath : undefined;
						if (p) candidatePaths.push(p);
					}
				} else if (Array.isArray(payload.verifyFrames)) {
					for (const vf of (payload.verifyFrames as Array<Record<string, unknown>>).slice(0, 4)) {
						if (typeof vf?.path === "string") candidatePaths.push(vf.path);
					}
				}
				if (candidatePaths.length > 0) {
					const loaded = await collectInlineImages(candidatePaths, 4);
					images.push(...loaded.images);
					payload = withInlineSkipWarnings(payload, loaded.skipReasons);
				}
			}
			return buildResultWithImages(payload, images);
		},
	});

	pi.registerTool({
		name: "android_shizuku",
		label: "Shizuku Shell",
		description:
			"Run privileged Android ADB/root commands via dual-engine Shizuku (UserService + automatic direct remote-process failover), manage settings/appops/permissions, probe system services via ShizukuBinderWrapper, list packages, or get/set system properties.",
		promptSnippet:
			"Run privileged Android ADB/root shell commands, manage settings/appops/permissions, probe system services, packages, and props via Shizuku",
		promptGuidelines: [
			'Use android_shizuku only for Android OS operations needing ADB/root privileges; prefer structured actions (packages, prop, settings, appops, permission, services, status) over raw exec when they cover the task.',
			'Shizuku automatically fails over from UserService to direct server remote_process when OEM ROMs block UserService; use action="rebind" only to explicitly retry UserService binding.',
		],
		namespace: MEDIA_NAMESPACE,
		exposure: "direct",
		defaultActive: initial.has("shizuku_shell"),
		annotations: { readOnlyHint: false, destructiveHint: true, openWorldHint: true },
		parameters: ShizukuParams,
		outputSchema: ShizukuOutputSchema,
		prepareArguments(raw) {
			if (!raw || typeof raw !== "object") return raw as Static<typeof ShizukuParams>;
			const obj = normalizePathFields(raw as Record<string, unknown>, ["cwd"]);
			if (!obj.action) obj.action = "exec";
			return obj as Static<typeof ShizukuParams>;
		},
		renderCall(args, theme) {
			const act = typeof args?.action === "string" ? args.action : "exec";
			const detail =
				act === "exec"
					? String(args?.command ?? "").slice(0, 72)
					: act === "prop"
						? `${args?.key ?? ""}${args?.value !== undefined ? `=${args.value}` : ""}`
						: act === "settings"
							? [args?.op ?? "get", args?.namespace ?? "", args?.key ?? ""].filter(Boolean).join(" ")
							: act === "appops"
								? [args?.op ?? "get", args?.packageName ?? "", args?.appOp ?? "", args?.mode ?? ""].filter(Boolean).join(" ")
								: act === "permission"
									? [args?.op ?? "check", args?.packageName ?? "server", args?.permission ?? ""].filter(Boolean).join(" ")
									: act === "services"
										? String(args?.service ?? args?.filter ?? "")
										: String(args?.filter ?? "");
			return textComponent([`${theme.bold("android_shizuku")} ${theme.fg("accent", act)}${detail ? ` ${theme.fg("muted", detail)}` : ""}`]);
		},
		renderResult(result, opts, theme) {
			const d = (result.details ?? {}) as Record<string, unknown>;
			let summary = theme.fg("muted", d.status === "running" ? "running" : "ok");
			const backendTag = d.backend === "remote_process" ? " [direct]" : "";
			if (typeof d.exitCode === "number") {
				const tone = d.exitCode === 0 ? "success" : "error";
				const dur = typeof d.durationMs === "number" ? ` (${d.durationMs}ms)` : "";
				const head = d.exitCode === 0 ? `uid=${d.uid ?? "?"}${backendTag}` : `exit=${d.exitCode} uid=${d.uid ?? "?"}${backendTag}`;
				summary = theme.fg(tone, `${head}${dur}`);
			} else if (Array.isArray(d.packages)) {
				summary = theme.fg("muted", `${d.packages.length} package(s)${backendTag}`);
			} else if (Array.isArray(d.services)) {
				summary = theme.fg("muted", `${d.services.length} service(s)${backendTag}`);
			} else if (typeof d.service === "string") {
				summary = theme.fg(d.binderAlive ? "success" : "warning", `${d.service}: ${d.binderAlive ? (d.interface ?? "alive") : "unavailable"}`);
			} else if (Array.isArray(d.entries)) {
				summary = theme.fg("muted", `${d.entries.length} setting(s)${backendTag}`);
			} else if (typeof d.granted === "boolean" && typeof d.permission === "string") {
				summary = theme.fg(d.granted ? "success" : "warning", `${d.permission}=${d.granted ? "granted" : "denied"}`);
			} else if (typeof d.executionBackend === "string") {
				summary = theme.fg(d.ready ? "success" : "warning", `ready=${Boolean(d.ready)} uid=${d.uid ?? -1} (${d.executionBackend})`);
			} else if (typeof d.key === "string") {
				summary = theme.fg("muted", `${d.key}=${d.value ?? ""}`);
			}
			return renderResultWithExpand(summary, result, opts, theme);
		},
		async execute(_toolCallId, params: Static<typeof ShizukuParams>, signal) {
			const action = params.action ?? "exec";
			const payload = params as unknown as Record<string, unknown>;
			if (action === "status") {
				const res = await bridgeCall<Record<string, unknown>>("/app/shizuku/status", {}, signal, 10_000);
				return buildResultWithImages(res, []);
			}
			if (action === "rebind") {
				const res = await bridgeCall<Record<string, unknown>>("/app/shizuku/rebind", {}, signal, 15_000);
				return buildResultWithImages(res, []);
			}
			if (action === "unbind") {
				const res = await bridgeCall<Record<string, unknown>>("/app/shizuku/unbind", {}, signal, 10_000);
				return buildResultWithImages(res, []);
			}
			if (action === "packages") {
				const res = await bridgeCall<Record<string, unknown>>("/app/shizuku/packages", payload, signal, 20_000);
				return buildResultWithImages(res, []);
			}
			if (action === "prop") {
				const res = await bridgeCall<Record<string, unknown>>("/app/shizuku/prop", payload, signal, 10_000);
				return buildResultWithImages(res, []);
			}
			if (action === "settings") {
				const res = await bridgeCall<Record<string, unknown>>("/app/shizuku/settings", payload, signal, 15_000);
				return buildResultWithImages(res, []);
			}
			if (action === "appops") {
				const res = await bridgeCall<Record<string, unknown>>("/app/shizuku/appops", payload, signal, 15_000);
				return buildResultWithImages(res, []);
			}
			if (action === "permission") {
				const res = await bridgeCall<Record<string, unknown>>("/app/shizuku/permission", payload, signal, 15_000);
				return buildResultWithImages(res, []);
			}
			if (action === "services") {
				const res = await bridgeCall<Record<string, unknown>>("/app/shizuku/services", payload, signal, 15_000);
				return buildResultWithImages(res, []);
			}
			const reqTimeout = Math.max(35_000, Math.min((params.timeoutMs ?? 30_000) + 10_000, 120_000));
			const res = await bridgeCall<Record<string, unknown>>(
				"/app/shizuku/exec",
				payload,
				signal,
				params.async || (params.timeoutMs ?? 30_000) > 30_000 ? 30_000 : reqTimeout,
			);
			if (typeof res.jobId === "string" && typeof res.status === "string") {
				const done = await waitForJob(res.jobId, {
					signal,
					maxWaitMs: Math.max(60_000, (params.timeoutMs ?? 300_000) + 30_000),
				});
				const jobPayload = done.output ?? (done as unknown as Record<string, unknown>);
				return buildResultWithImages(jobPayload, []);
			}
			return buildResultWithImages(res, []);
		},
	});

	pi.registerTool({
		name: "web_browser",
		label: "Built-in Browser",
		description: "Control the built-in Chromium browser (headless background + interactive floating/full-screen view, up to 6 tabs with target=_blank popup tracking & tab switching): open URLs/local HTML (with hardened stealth + local HTTPS support), inspect compact semantic ARIA ref trees (e1/e2... across DOM, Shadow DOM, and same-origin iframes, with occlusion filtering, modal scoping, role/query filtering, scrollable container hints, and diff), interact via click/hover/check/uncheck/type(slowly)/fill_form/select/press_key(native KeyEvent + chords)/drag/scroll/wait/batch, navigate history, eval async JS, stream-download files of any size up to available storage (HTTP/blob/data directly to workspace/downloads with progress/cancel/export) and upload local files, configure JS dialog policies, inspect 2-stage network requests (list + requestId full 64KB body) & console logs, manage cookies/storage/multi-origin auth state/route mocking/offline mode, capture full-viewport/SoM screenshots or PDF, hand off login/CAPTCHA via request_user, and close.",
		promptSnippet: "Control built-in Chromium browser (open, ARIA ref snapshot/diff, click/type/fill_form/select/press_key/drag/wait/batch/tab, streaming download/upload, dialog/storage/state/route/network/console/offline, SoM screenshot, PDF, request_user)",
		promptGuidelines: [
			"With web_browser, call action=\"snapshot\" after open/navigation for compact ARIA refs (e1, e2...; auto-scopes to active modals and hides occluded elements; pass scope=\"all\", role=..., query=..., or diff=true), then act via ref in click/hover/check/uncheck/type/fill_form/select/press_key/drag/upload or chain up to 20 steps with action=\"batch\".",
			"With web_browser, all downloads stream directly to workspace/downloads (readable path/hostPath, no 100MB cap, supports HTTP/blob/data + cancel/export via downloads); use network(requestId=\"req_N\") for full 64KB API response bodies and tab(tabAction=\"list|new|switch|close\") for multi-tab workflows.",
			"With web_browser, check post-action feedback (urlChanged, modalActive, occludedBy, stale_ref, openedTabId, newDownloads), use screenshot(annotate=true, inlineImage=true) for visual/canvas grounding, request_user immediately for login/2FA/CAPTCHA, and action=\"close\" when finished.",
		],
		namespace: MEDIA_NAMESPACE,
		exposure: "direct",
		executionMode: "sequential",
		defaultActive: initial.has("gpu_renderer"),
		annotations: { readOnlyHint: false, destructiveHint: false, openWorldHint: true },
		parameters: WebBrowserParams,
		outputSchema: WebOutputSchema,
		prepareArguments(raw) {
			if (!raw || typeof raw !== "object") return raw as Static<typeof WebBrowserParams>;
			const obj = normalizePathFields(raw as Record<string, unknown>, [
				"outputPath",
				"htmlPath",
				"url",
				"file",
				"statePath",
			]);
			if (Array.isArray(obj.files)) {
				obj.files = obj.files.map((v) => (typeof v === "string" ? v.trim().replace(/^@+/, "") : v));
			}
			if (obj.action === "dblclick" || obj.action === "double_click") {
				obj.action = "click";
				obj.doubleClick = true;
			} else if (obj.action === "dismiss_dialog") {
				obj.action = "handle_dialog";
				if (obj.dialogAction === undefined) obj.dialogAction = "dismiss";
			} else if (obj.action === "accept_dialog") {
				obj.action = "handle_dialog";
				if (obj.dialogAction === undefined) obj.dialogAction = "accept";
			} else if (obj.action === "unroute") {
				obj.action = "route";
				if (obj.routeAction === undefined) obj.routeAction = "remove";
			} else if (obj.action === "session_storage") {
				obj.action = "storage";
				if (obj.storageType === undefined) obj.storageType = "session";
			} else if (obj.action === "save_state" || obj.action === "export_state") {
				obj.action = "state";
				if (obj.stateAction === undefined) obj.stateAction = "export";
			} else if (obj.action === "load_state" || obj.action === "import_state") {
				obj.action = "state";
				if (obj.stateAction === undefined) obj.stateAction = "import";
			} else if (obj.action === "new_tab") {
				obj.action = "tab";
				if (obj.tabAction === undefined) obj.tabAction = "new";
			} else if (obj.action === "switch_tab") {
				obj.action = "tab";
				if (obj.tabAction === undefined) obj.tabAction = "switch";
			} else if (obj.action === "close_tab") {
				obj.action = "tab";
				if (obj.tabAction === undefined) obj.tabAction = "close";
			} else if (obj.action === "cancel_download") {
				obj.action = "downloads";
				if (obj.downloadAction === undefined) obj.downloadAction = "cancel";
			} else if (obj.action === "export_download") {
				obj.action = "downloads";
				if (obj.downloadAction === undefined) obj.downloadAction = "export";
			}
			const aliasMap: Record<string, string> = {
				goto: "open",
				navigate: "open",
				snap: "snapshot",
				find: "snapshot",
				mouse_over: "hover",
				fill: "type",
				input: "type",
				batch_fill: "fill_form",
				form_fill: "fill_form",
				press: "press_key",
				hotkey: "press_key",
				key: "press_key",
				drag_and_drop: "drag",
				dnd: "drag",
				refresh: "reload",
				go_back: "back",
				go_forward: "forward",
				tabs: "tab",
				list: "sessions",
				get_cookies: "cookies",
				set_cookies: "cookies",
				upload_file: "upload",
				file_upload: "upload",
				set_input_files: "upload",
				list_downloads: "downloads",
				get_downloads: "downloads",
				dialog: "handle_dialog",
				mock: "route",
				intercept: "route",
				local_storage: "storage",
				console_messages: "console",
				logs: "console",
				set_offline: "offline",
				run_steps: "batch",
				chain: "batch",
			};
			if (typeof obj.action === "string" && aliasMap[obj.action]) {
				obj.action = aliasMap[obj.action];
			}
			return obj as Static<typeof WebBrowserParams>;
		},
		renderCall(args, theme) {
			const action = typeof args?.action === "string" ? args.action : "…";
			const headedTag = args?.headed === true ? ` ${theme.fg("muted", "[live]")}` : "";
			const target = action === "request_user"
				? (args?.reason ?? args?.url ?? "")
				: action === "press_key"
					? (args?.key ?? "")
					: action === "upload"
						? (Array.isArray(args?.files) ? `${args.files.length} file(s)` : (args?.file ?? args?.ref ?? ""))
						: action === "fill_form"
							? (Array.isArray(args?.fields) ? `${args.fields.length} field(s)` : "")
							: action === "batch"
								? (Array.isArray(args?.steps) ? `${args.steps.length} step(s)` : "")
								: action === "tab"
									? ([args?.tabAction, args?.targetSessionId ?? args?.url ?? (typeof args?.tabIndex === "number" ? `#${args.tabIndex}` : "")].filter(Boolean).join(" "))
									: action === "route"
										? (args?.pattern ?? args?.routeAction ?? "")
										: action === "offline"
											? (args?.offline === false ? "online" : "offline")
											: (
												args?.requestId ??
												args?.downloadId ??
												args?.query ??
												args?.role ??
												args?.url ??
												args?.ref ??
												args?.selector ??
												args?.statePath ??
												args?.dialogAction ??
												args?.waitForText ??
												args?.waitForTextGone ??
												args?.waitForSelector ??
												args?.waitForSelectorGone ??
												(args?.diff === true ? "[diff]" : undefined) ??
												(typeof args?.networkIdleMs === "number" ? `idle ${args.networkIdleMs}ms` : undefined) ??
												args?.sessionId ??
												""
											);
			return textComponent([`${theme.bold("web_browser")} ${theme.fg("accent", action)}${headedTag}${target ? ` ${theme.fg("muted", String(target).slice(0, 64))}` : ""}`]);
		},
		renderResult(result, opts, theme) {
			const d = (result.details ?? {}) as Record<string, unknown>;
			let summary = theme.fg("muted", "ok");
			if (typeof d.completed === "boolean" || typeof d.cancelled === "boolean" || typeof d.timedOut === "boolean") {
				const status = d.completed
					? theme.fg("success", "User completed")
					: d.cancelled
						? theme.fg("warning", "User cancelled")
						: theme.fg("warning", "Timed out");
				const dest = d.title || d.url ? ` · ${String(d.title || d.url).slice(0, 60)}` : "";
				summary = `${status}${theme.fg("muted", dest)}`;
			} else if (typeof d.downloaded === "boolean" || (typeof d.filename === "string" && typeof d.status === "string" && d.target)) {
				const okDl = d.status === "completed" || d.downloaded === true;
				const label = `${d.filename ?? d.path ?? "file"} ${formatBytesShort(d.bytes)}`.trim();
				summary = okDl
					? theme.fg("success", `Downloaded ${label}`)
					: theme.fg("warning", `Download ${String(d.status || "failed")}${d.error ? `: ${String(d.error).slice(0, 48)}` : ""}`);
			} else if (typeof d.uploaded === "boolean") {
				summary = d.uploaded
					? theme.fg("success", `Uploaded ${d.fileCount ?? 1} file(s)`)
					: theme.fg("warning", `Upload failed${d.reason ? ` (${d.reason})` : ""}`);
			} else if (typeof d.completedSteps === "number" && typeof d.totalSteps === "number") {
				summary = d.failedSteps === 0
					? theme.fg("success", `Batch ${d.completedSteps}/${d.totalSteps} step(s) ok`)
					: theme.fg("warning", `Batch ${d.completedSteps}/${d.totalSteps} ok, ${d.failedSteps} failed`);
			} else if (typeof d.filledCount === "number") {
				summary = d.failedCount === 0
					? theme.fg("success", `Filled ${d.filledCount} field(s)`)
					: theme.fg("warning", `Filled ${d.filledCount}, failed ${d.failedCount}`);
			} else if (d.path) {
				const som = d.annotated === true ? "[SoM] " : "";
				const dims = typeof d.width === "number" && typeof d.height === "number" ? ` ${d.width}×${d.height}` : "";
				summary = theme.fg("success", `${som}${d.path}${dims} ${formatBytesShort(d.bytes)}`.trim());
			} else if (typeof d.changed === "boolean" && typeof d.addedCount === "number") {
				const delta = d.changed ? `+${d.addedCount}/-${d.removedCount ?? 0}` : "no changes";
				const modalTag = d.modalActive === true ? " [modal]" : "";
				summary = theme.fg("muted", `diff ${delta}${modalTag}`);
			} else if (typeof d.elementCount === "number" || Array.isArray(d.elements)) {
				const count = typeof d.elementCount === "number" ? d.elementCount : (d.elements as unknown[]).length;
				const modalTag = d.modalActive === true ? " [modal]" : "";
				const titlePart = d.title ? ` · ${String(d.title).slice(0, 44)}` : "";
				summary = theme.fg("muted", `${count} element(s)${modalTag}${titlePart}`);
			} else if (Array.isArray(d.downloads)) {
				summary = theme.fg("muted", `${d.downloads.length} download(s)`);
			} else if (Array.isArray(d.routes)) {
				summary = theme.fg("muted", `${d.routes.length} active route(s)`);
			} else if (Array.isArray(d.console)) {
				summary = theme.fg("muted", `${d.console.length} console entry(ies)`);
			} else if (Array.isArray(d.sessions)) {
				summary = theme.fg("muted", `${d.sessions.length} active tab(s)`);
			} else if (typeof d.count === "number" && Array.isArray(d.requests)) {
				summary = theme.fg("muted", `${d.count} network request(s)`);
			} else if (typeof d.offline === "boolean") {
				summary = theme.fg("muted", d.offline ? "Offline mode enabled" : "Online mode restored");
			} else if (typeof d.matched === "boolean") {
				summary = d.matched
					? theme.fg("success", `Ready (${d.elapsedMs ?? 0}ms)`)
					: theme.fg("warning", `Wait timed out (${d.elapsedMs ?? 0}ms)`);
			} else if (d.title || d.url) {
				const tabTag = d.openedTabId ? ` [new tab ${d.openedTabId}]` : "";
				summary = theme.fg("muted", `${d.title ? `${d.title} — ` : ""}${d.url ?? ""}${tabTag}`.slice(0, 96));
			}
			return renderResultWithExpand(summary, result, opts, theme);
		},
		async execute(_toolCallId, params: Static<typeof WebBrowserParams>, signal, _onUpdate, ctx) {
			const endpointMap: Record<string, string> = {
				open: "/app/browser/open",
				snapshot: "/app/browser/snapshot",
				click: "/app/browser/click",
				hover: "/app/browser/hover",
				check: "/app/browser/check",
				uncheck: "/app/browser/uncheck",
				type: "/app/browser/type",
				fill_form: "/app/browser/fill_form",
				select: "/app/browser/select",
				press_key: "/app/browser/press_key",
				drag: "/app/browser/drag",
				scroll: "/app/browser/scroll",
				wait: "/app/browser/wait",
				back: "/app/browser/back",
				forward: "/app/browser/forward",
				reload: "/app/browser/reload",
				eval: "/app/browser/eval",
				extract: "/app/browser/extract",
				screenshot: "/app/browser/screenshot",
				pdf: "/app/browser/pdf",
				download: "/app/browser/download",
				downloads: "/app/browser/downloads",
				upload: "/app/browser/upload",
				handle_dialog: "/app/browser/handle_dialog",
				network: "/app/browser/network",
				console: "/app/browser/console",
				cookies: "/app/browser/cookies",
				storage: "/app/browser/storage",
				state: "/app/browser/state",
				route: "/app/browser/route",
				offline: "/app/browser/offline",
				batch: "/app/browser/batch",
				tab: "/app/browser/tab",
				request_user: "/app/browser/request_user",
				sessions: "/app/browser/sessions",
				close: "/app/browser/close",
			};
			const endpoint = endpointMap[params.action];
			if (!endpoint) throw new Error(`Unsupported web_browser action: ${String(params.action)}`);
			const timeoutMs = params.action === "request_user"
				? Math.min(Math.max((typeof params.timeoutMs === "number" ? params.timeoutMs : 180_000) + 15_000, 60_000), 330_000)
				: params.action === "download"
					? Math.min(Math.max((typeof params.timeoutMs === "number" ? params.timeoutMs : 60_000) + 15_000, 60_000), 315_000)
					: params.action === "batch"
						? Math.min(Math.max((typeof params.timeoutMs === "number" ? params.timeoutMs : 120_000) + 15_000, 60_000), 195_000)
						: Math.min(Math.max((typeof params.timeoutMs === "number" ? params.timeoutMs : 45_000) + 15_000, 60_000), 90_000);
			let res = await bridgeCall<Record<string, unknown>>(
				endpoint,
				withRequestCwd(params as unknown as Record<string, unknown>, ctx),
				signal,
				timeoutMs,
			);
			const images: InlineImageContent[] = [];
			if (params.action === "screenshot" && params.inlineImage) {
				const loaded = await collectInlineImages([typeof res.path === "string" ? res.path : undefined], 1);
				images.push(...loaded.images);
				res = withInlineSkipWarnings(res, loaded.skipReasons);
			}
			return buildResultWithImages(res, images);
		},
	});

	pi.registerCommand("android-bridge", {
		description: "Inspect Android native bridge status, active studio/media jobs, clear cache, or close headless browsers",
		getArgumentCompletions(prefix) {
			const subs = [
				{ value: "status", label: "status", description: "Show Android bridge capabilities & Shizuku status" },
				{ value: "jobs", label: "jobs", description: "List recent/active background render & Shizuku jobs" },
				{ value: "cancel", label: "cancel <jobId>", description: "Cancel a running background job" },
				{ value: "clear-cache", label: "clear-cache", description: "Clear Studio segment LRU cache" },
				{ value: "close-browsers", label: "close-browsers", description: "Close all active headless WebView sessions" },
				{ value: "rebind-shizuku", label: "rebind-shizuku", description: "Reset failover & rebind Shizuku UserService" },
				{ value: "unbind-shizuku", label: "unbind-shizuku", description: "Unbind the Shizuku UserService" },
			];
			const p = prefix.trim().toLowerCase();
			return p ? subs.filter((s) => s.value.startsWith(p)) : subs;
		},
		async handler(args, ctx) {
			const parts = args.trim().split(/\s+/).filter(Boolean);
			const sub = (parts[0] ?? "status").toLowerCase();
			try {
				if (sub === "jobs") {
					const res = await bridgeCall<{ jobs: JobStatus[] }>("/app/jobs", { limit: 15 }, undefined, 5_000);
					const list = res.jobs ?? [];
					const summary = list.length === 0
						? "No background media/studio jobs."
						: list.map((j) => `${j.jobId} [${j.status}] ${j.progress}% (${j.stage})`).join("\n");
					ctx.ui.notify(summary, "info");
				} else if (sub === "cancel" && parts[1]) {
					const res = await bridgeCall("/app/jobs/cancel", { jobId: parts[1] }, undefined, 5_000);
					ctx.ui.notify(`Cancelled ${parts[1]}: ${JSON.stringify(res)}`, "info");
				} else if (sub === "clear-cache") {
					const res = await bridgeCall<{ freedBytes?: number }>("/app/studio/cache_clear", {}, undefined, 5_000);
					ctx.ui.notify(`Cleared Studio cache (${formatBytesShort(res.freedBytes) || "0B"}).`, "info");
				} else if (sub === "close-browsers") {
					const res = await bridgeCall<{ closed: number }>("/app/browser/close_all", {}, undefined, 5_000);
					ctx.ui.notify(`Closed ${res.closed ?? 0} headless browser session(s).`, "info");
				} else if (sub === "rebind-shizuku") {
					const res = await bridgeCall<Record<string, unknown>>("/app/shizuku/rebind", {}, undefined, 10_000);
					ctx.ui.notify(`Shizuku backend: ${String(res.executionBackend ?? "unknown")} (bound=${Boolean(res.userServiceBound)})`, "info");
				} else if (sub === "unbind-shizuku") {
					await bridgeCall("/app/shizuku/unbind", {}, undefined, 5_000);
					ctx.ui.notify("Shizuku UserService unbound.", "info");
				} else {
					const health = await bridgeHealth();
					if (!health) {
						ctx.ui.notify("Android local bridge is not reachable.", "warning");
						return;
					}
					const caps = health.capabilities.map((c) => `${c.id}: ${c.usable ? "ON" : "off"}`).join(" · ");
					ctx.ui.notify(`Android Bridge v${health.version} (API ${health.sdkInt})\n${caps}`, "info");
				}
			} catch (err) {
				ctx.ui.notify(err instanceof Error ? err.message : String(err), "error");
			}
		},
	});

	const syncActiveTools = (usable: Set<string>, newlyUsable: Set<string>): boolean => {
		const allowedDirect = new Set<string>();
		const newlyEnabledDirect = new Set<string>();
		for (const tool of DIRECT_TOOLS) {
			if (tool.capabilities.some((cap) => usable.has(cap))) allowedDirect.add(tool.name);
			if (tool.capabilities.some((cap) => newlyUsable.has(cap))) newlyEnabledDirect.add(tool.name);
		}

		try {
			const current = pi.getActiveTools();
			const next: string[] = [];
			const seen = new Set<string>();

			// Preserve the user's explicit tool selection (including tools disabled via Tools screen
			// or omitted from settings.json `defaultTools`). Only remove bridge tools whose backing
			// device capability was disabled, and only auto-add tools for capabilities newly turned on.
			for (const name of current) {
				if (DIRECT_NAMES.has(name) && !allowedDirect.has(name)) continue;
				if (!seen.has(name)) {
					next.push(name);
					seen.add(name);
				}
			}

			for (const name of newlyEnabledDirect) {
				if (!seen.has(name)) {
					next.push(name);
					seen.add(name);
				}
			}

			const unchanged = next.length === current.length && next.every((n, i) => current[i] === n);
			if (!unchanged) {
				pi.setActiveTools(next);
			}
		} catch {
			// Host without dynamic setActiveTools: defaultActive already applied.
		}
		return usable.size > 0;
	};

	pi.on("before_agent_start", async (event) => {
		const live = await usableCapabilitySet();
		const effective = live ?? (await loadInitialUsableCapabilities()) ?? lastKnownUsable;
		const newlyUsable = new Set<string>();
		for (const cap of effective) {
			if (!lastKnownUsable.has(cap)) newlyUsable.add(cap);
		}
		lastKnownUsable = new Set<string>(effective);
		syncActiveTools(effective, newlyUsable);
		const sections = (event as { systemPromptOptions?: { sections?: Record<string, string> } })
			.systemPromptOptions?.sections;
		if (sections && "android_media" in sections) delete sections.android_media;
		return undefined;
	});

	pi.on("agent_end", async () => {
		if (lastKnownUsable.has("gpu_renderer")) {
			await bridgeCall("/app/browser/freeze", {}, undefined, 2_000).catch(() => {});
		}
	});

	pi.on("session_switch", async () => {
		if (lastKnownUsable.has("gpu_renderer")) {
			await bridgeCall("/app/browser/session_switch", {}, undefined, 3_000).catch(() => {});
		}
	});

	pi.on("session_shutdown", async () => {
		await bridgeCall("/app/browser/close_all", {}, undefined, 3_000).catch(() => {});
	});
}
