/**
 * Built-in Pi extension (`builtin:pi-android-bridge`) — Media Architecture v4.
 *
 * 4 focused native Android tools across 4 opt-in capability groups:
 *  - `media_library`    [direct]   MediaStore list/browse/stats/albums/thumbnails, batch inspect, EXIF/XMP edit/strip, frames, strip, unified single-pass analyze, contact_sheet, scene_cuts, GPU scan, BS.1770-5 analyze_audio, import, save
 *  - `studio`           [direct]   3-Tier Media3 1.11 hardware pipeline + HyperFrames WebView OES (check / still / preview / render / pdf / cache_clear)
 *  - `android_shizuku`  [direct]   Full Android shell via official Shizuku UserService (ADB/root, packages, props, settings, appops, permissions, services)
 *  - `web_browser`      [direct]   Dual-mode Chromium WebView browser (headless background + interactive foreground takeover)
 *
 * Also exposes the capability-bound bundled media skills via `resources_discover` (zero recursive PRoot crawl).
 */
import { writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import {
	DEFAULT_MAX_BYTES,
	DEFAULT_MAX_LINES,
	type ExtensionAPI,
	formatSize,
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
		mode: Type.Optional(Type.String()),
		path: Type.Optional(Type.String()),
		hostPath: Type.Optional(Type.String()),
		bytes: Type.Optional(Type.Number()),
		count: Type.Optional(Type.Number()),
		totalCount: Type.Optional(Type.Number()),
		imageCount: Type.Optional(Type.Number()),
		videoCount: Type.Optional(Type.Number()),
		audioCount: Type.Optional(Type.Number()),
		favoriteCount: Type.Optional(Type.Number()),
		albumCount: Type.Optional(Type.Number()),
		totalSizeBytes: Type.Optional(Type.Number()),
		durationMs: Type.Optional(Type.Number()),
		mediaVersion: Type.Optional(Type.String()),
		generation: Type.Optional(Type.Number()),
		partialAccess: Type.Optional(Type.Boolean()),
		items: Type.Optional(Type.Array(Type.Any())),
		albums: Type.Optional(Type.Array(Type.Any())),
		frames: Type.Optional(Type.Array(Type.Any())),
		thumbnails: Type.Optional(Type.Array(Type.Any())),
		shots: Type.Optional(Type.Array(Type.Any())),
		cutsMs: Type.Optional(Type.Array(Type.Number())),
		inspect: Type.Optional(Type.Any()),
		strip: Type.Optional(Type.Any()),
		sceneCuts: Type.Optional(Type.Any()),
		audio: Type.Optional(Type.Any()),
		integratedLufs: Type.Optional(Type.Number()),
		bpm: Type.Optional(Type.Number()),
		exif: Type.Optional(Type.Any()),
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

const FrameItemSpec = Type.Object({
	source: Type.String({ description: "Video/image path or content:// URI" }),
	timestampsMs: Type.Optional(Type.Array(Type.Number(), { description: "Target frame timestamps in ms" })),
	intervalMs: Type.Optional(Type.Number({ description: "Uniform sample interval in ms" })),
	exact: Type.Optional(Type.Boolean({ description: "Frame-accurate decode instead of nearest sync frame" })),
	maxWidth: Type.Optional(Type.Number({ description: "Max output width in px (128..3840)" })),
	format: Type.Optional(StringEnum(["jpg", "png", "webp"] as const)),
	quality: Type.Optional(Type.Number({ description: "Encoder quality 1..100" })),
	thumbnail: Type.Optional(Type.Boolean({ description: "Extract single representative thumbnail" })),
});

const ScanRegionSpec = Type.Object(
	{
		x: Type.Number({ description: "Left coordinate in [0..1] or pixels" }),
		y: Type.Number({ description: "Top coordinate in [0..1] or pixels" }),
		w: Type.Number({ description: "Region width in [0..1] or pixels" }),
		h: Type.Number({ description: "Region height in [0..1] or pixels" }),
	},
	{ description: "scan: crop box {x,y,w,h} in normalized [0..1] or pixels (omit for full frame)" },
);

const MediaLibraryParams = Type.Object({
	action: StringEnum(
		[
			"list",
			"browse",
			"thumbnail",
			"stats",
			"albums",
			"inspect",
			"analyze",
			"exif",
			"frames",
			"strip",
			"analyze_audio",
			"contact_sheet",
			"scene_cuts",
			"scan",
			"import",
			"save",
		] as const,
		{ description: "Operation to perform (prefer browse for gallery overview, analyze for single-video inspection)" },
	),
	source: Type.Optional(Type.String({ description: "Local path or MediaStore content:// URI" })),
	sources: Type.Optional(Type.Array(Type.String(), { description: "Batch sources for inspect/thumbnail/frames/contact_sheet/analyze_audio" })),
	items: Type.Optional(Type.Array(FrameItemSpec, { description: "frames: per-source extraction specs" })),
	type: Type.Optional(StringEnum(["all", "visual", "video", "image", "audio"] as const, { description: "list/browse/albums: media filter (browse defaults to visual image+video)" })),
	query: Type.Optional(Type.String({ description: "list/browse: display name substring filter" })),
	album: Type.Optional(Type.String({ description: "list/browse/import/save: album or folder name" })),
	limit: Type.Optional(Type.Number({ description: "list/browse: max items (list 1..1000 def 40; browse 1..36 def 16)" })),
	offset: Type.Optional(Type.Number({ description: "list/browse: SQL pagination offset (def 0)" })),
	sortBy: Type.Optional(StringEnum(["dateModified", "dateAdded", "dateTaken", "name", "size", "duration"] as const)),
	sortOrder: Type.Optional(StringEnum(["desc", "asc"] as const)),
	minDurationMs: Type.Optional(Type.Number({ description: "list/browse: minimum duration in ms" })),
	maxDurationMs: Type.Optional(Type.Number({ description: "list/browse: maximum duration in ms" })),
	minWidth: Type.Optional(Type.Number({ description: "list/browse: minimum pixel width or height" })),
	afterSec: Type.Optional(Type.Number({ description: "list/browse: modified after Unix timestamp (sec)" })),
	beforeSec: Type.Optional(Type.Number({ description: "list/browse: modified before Unix timestamp (sec)" })),
	favoriteOnly: Type.Optional(Type.Boolean({ description: "list/browse: return only favorited gallery items (API 30+)" })),
	sinceGeneration: Type.Optional(Type.Number({ description: "list/browse: incremental sync after MediaStore generation (API 30+)" })),
	volume: Type.Optional(Type.String({ description: "list/browse/albums/stats: MediaStore volume name (def external)" })),
	include: Type.Optional(
		Type.Array(StringEnum(["inspect", "strip", "scene_cuts", "audio"] as const), {
			description: "analyze: sections to compute in one pass (def all 4)",
		}),
	),
	stripAll: Type.Optional(Type.Boolean({ description: "exif: strip GPS, camera, XMP, and JPEG comments" })),
	inPlace: Type.Optional(Type.Boolean({ description: "exif: overwrite workspace file in-place instead of copying" })),
	tags: Type.Optional(Type.Record(Type.String(), Type.Any(), { description: "exif: tag map to write (UTF-8 via XMP); omit tags & stripAll to read" })),
	outputPath: Type.Optional(Type.String({ description: "Output file path for browse/analyze/sheet/strip/exif/import" })),
	outputDir: Type.Optional(Type.String({ description: "Output directory for frames/thumbnail/strip/import" })),
	destPath: Type.Optional(Type.String({ description: "import/save: destination file path or name" })),
	displayName: Type.Optional(Type.String({ description: "import/save: output display filename" })),
	timestampsMs: Type.Optional(Type.Array(Type.Number(), { description: "frames/strip/contact_sheet: explicit timestamps in ms" })),
	strictTimestamps: Type.Optional(Type.Boolean({ description: "frames: error instead of clamping out-of-range timestamps" })),
	failOnMissing: Type.Optional(Type.Boolean({ description: "frames: error if any requested frame fails to decode" })),
	intervalMs: Type.Optional(Type.Number({ description: "frames: uniform sampling interval in ms" })),
	thumbnail: Type.Optional(Type.Boolean({ description: "frames: extract representative video thumbnail" })),
	exact: Type.Optional(Type.Boolean({ description: "Frame-accurate decode (def false for strip/contact_sheet)" })),
	async: Type.Optional(Type.Boolean({ description: "frames/save: execute as background job with progress" })),
	maxWidth: Type.Optional(Type.Number({ description: "frames/thumbnail/scan: max width px" })),
	format: Type.Optional(StringEnum(["jpg", "png", "webp"] as const, { description: "Output image format (def jpg)" })),
	quality: Type.Optional(Type.Number({ description: "Image encoder quality 1..100" })),
	inlineImage: Type.Optional(Type.Boolean({ description: "Attach output image(s) inline for visual inspection" })),
	buckets: Type.Optional(Type.Number({ description: "strip/analyze: number of timeline tiles 2..48 (def 12)" })),
	beatAligned: Type.Optional(Type.Boolean({ description: "strip: align tiles to detected audio beats" })),
	measureLuma: Type.Optional(Type.Boolean({ description: "strip: compute per-tile luminance stats" })),
	columns: Type.Optional(Type.Number({ description: "Grid columns for browse/strip/contact_sheet/analyze" })),
	rows: Type.Optional(Type.Number({ description: "Grid rows for single-video contact_sheet" })),
	tileWidth: Type.Optional(Type.Number({ description: "Tile width px for browse/strip/contact_sheet/analyze" })),
	showTimestamps: Type.Optional(Type.Boolean({ description: "Draw index/timestamp badges on tiles (def true)" })),
	framesPerSource: Type.Optional(Type.Number({ description: "contact_sheet: sampled frames per source (def 1 batch)" })),
	startMs: Type.Optional(Type.Number({ description: "Window start time in ms" })),
	endMs: Type.Optional(Type.Number({ description: "Window end time in ms" })),
	computeBeats: Type.Optional(Type.Boolean({ description: "analyze_audio/analyze: detect BPM and beat grid (def true)" })),
	summary: Type.Optional(Type.Boolean({ description: "analyze_audio: return compact summary (def true)" })),
	maxBeats: Type.Optional(Type.Number({ description: "analyze_audio: max beat timestamps returned" })),
	maxOnsets: Type.Optional(Type.Number({ description: "analyze_audio: max onset timestamps returned" })),
	speechDetectionMode: Type.Optional(StringEnum(["auto", "energy"] as const, { description: "analyze_audio/analyze: VAD mode (def auto)" })),
	threshold: Type.Optional(Type.Number({ description: "scene_cuts/analyze: cut threshold 0.1..0.9 (def 0.36)" })),
	sampleIntervalMs: Type.Optional(Type.Number({ description: "scene_cuts: sampling interval in ms" })),
	maxSamples: Type.Optional(Type.Number({ description: "scan/scene_cuts/analyze: max samples (def 180)" })),
	minShotDurationMs: Type.Optional(Type.Number({ description: "scene_cuts/analyze: min shot duration ms (def 800)" })),
	contactSheet: Type.Optional(Type.Boolean({ description: "scene_cuts: also stitch shot-midpoint sheet in Pass-1" })),
	compact: Type.Optional(Type.Boolean({ description: "inspect(sources): compact probe rows" })),
	timeline: Type.Optional(Type.Boolean({ description: "analyze_audio: include bounded LUFS/peak curve & anomalies" })),
	maxTimelinePoints: Type.Optional(Type.Number({ description: "analyze_audio(timeline): max points 16..1000 (def 120)" })),
	overwrite: Type.Optional(Type.Boolean({ description: "save: replace existing app-owned entry (def true)" })),
	stepMs: Type.Optional(Type.Number({ description: "scan: sample interval ms, 0 = every frame (def 33)" })),
	region: Type.Optional(ScanRegionSpec),
	detectors: Type.Optional(Type.Array(StringEnum(["black", "freeze", "scene"] as const), { description: "scan: detectors to run" })),
	zThreshold: Type.Optional(Type.Number({ description: "scan: anomaly z-score threshold (def 3.5)" })),
});

const StudioRectSpec = Type.Object(
	{
		x: Type.Number({ description: "Left position in normalized [0..1]" }),
		y: Type.Number({ description: "Top position in normalized [0..1]" }),
		w: Type.Number({ description: "Width in normalized [0..1]" }),
		h: Type.Number({ description: "Height in normalized [0..1]" }),
	},
	{ description: "PiP/split-screen frame box {x,y,w,h} in normalized [0..1]" },
);

const StudioSpeedSegmentSpec = Type.Object(
	{
		startMs: Type.Number({ description: "Clip-local segment start in ms" }),
		endMs: Type.Optional(Type.Number({ description: "Optional clip-local end in ms (omit = to clip end)" })),
		speed: Type.Number({ description: "Playback speed multiplier 0.25..8.0" }),
	},
	{ description: "Piecewise variable speed segment for Media3 SpeedProvider" },
);

const StudioVideoEffectSpec = Type.Object(
	{
		type: StringEnum(
			[
				"crop",
				"scale_rotate",
				"lanczos",
				"brightness",
				"contrast",
				"hsl",
				"rgb",
				"filter",
				"lut",
				"blur",
				"blur_bg",
				"alpha",
				"fps",
				"text",
				"image",
			] as const,
			{ description: "Official Media3 GPU effect type" },
		),
		startMs: Type.Optional(Type.Number({ description: "Active interval start ms (not for crop/scale_rotate/lanczos/fps/blur_bg)" })),
		endMs: Type.Optional(Type.Number({ description: "Active interval end ms (not for crop/scale_rotate/lanczos/fps/blur_bg)" })),
		left: Type.Optional(Type.Number({ description: "crop: NDC left edge -1..1 (def -1)" })),
		right: Type.Optional(Type.Number({ description: "crop: NDC right edge -1..1 (def 1)" })),
		bottom: Type.Optional(Type.Number({ description: "crop: NDC bottom edge -1..1 (def -1)" })),
		top: Type.Optional(Type.Number({ description: "crop: NDC top edge -1..1 (def 1)" })),
		scaleX: Type.Optional(Type.Number({ description: "scale_rotate/text/image: 0.05..8; blur_bg: 0.33..1 (def 0.75)" })),
		scaleY: Type.Optional(Type.Number({ description: "scale_rotate/text/image: 0.05..8; blur_bg: 0.33..1 (def 0.75)" })),
		rotationDegrees: Type.Optional(Type.Number({ description: "scale_rotate/text/image: rotation degrees CCW" })),
		width: Type.Optional(Type.Number({ description: "lanczos: target width px (1..4096)" })),
		height: Type.Optional(Type.Number({ description: "lanczos: target height px (1..4096)" })),
		flexibleOrientation: Type.Optional(Type.Boolean({ description: "lanczos: auto-match portrait/landscape orientation" })),
		value: Type.Optional(Type.Number({ description: "brightness/contrast (-1..1) or alpha (0..1)" })),
		hue: Type.Optional(Type.Number({ description: "hsl: hue shift in degrees" })),
		saturation: Type.Optional(Type.Number({ description: "hsl: saturation adjustment -100..100" })),
		lightness: Type.Optional(Type.Number({ description: "hsl: lightness adjustment -100..100" })),
		red: Type.Optional(Type.Number({ description: "rgb: red channel scale 0..4 (def 1)" })),
		green: Type.Optional(Type.Number({ description: "rgb: green channel scale 0..4 (def 1)" })),
		blue: Type.Optional(Type.Number({ description: "rgb: blue channel scale 0..4 (def 1)" })),
		mode: Type.Optional(StringEnum(["grayscale", "inverted"] as const, { description: "filter: grayscale or inverted" })),
		path: Type.Optional(Type.String({ description: "lut: .cube or N×N² PNG path; image: overlay image path" })),
		sigma: Type.Optional(Type.Number({ description: "blur/blur_bg: Gaussian sigma 0.1..64 (def 8 / 20)" })),
		numStdDev: Type.Optional(Type.Number({ description: "blur/blur_bg: kernel std devs 0.5..4 (def 2)" })),
		targetFps: Type.Optional(Type.Number({ description: "fps: FrameDropEffect target fps 0.5..120 (def 24)" })),
		inputFps: Type.Optional(Type.Number({ description: "fps: optional source fps hint for exact integer simple frame-drop" })),
		text: Type.Optional(Type.String({ description: "text: overlay text (supports {time}, {timecode}, {seconds} via native CanvasOverlay)" })),
		color: Type.Optional(Type.String({ description: "text: foreground hex color (def #FFFFFF)" })),
		backgroundColor: Type.Optional(Type.String({ description: "text: optional background pill hex color" })),
		sizePx: Type.Optional(Type.Number({ description: "text: font size px 10..256 (def 48)" })),
		bold: Type.Optional(Type.Boolean({ description: "text: bold typeface" })),
		x: Type.Optional(Type.Number({ description: "text/image: NDC horizontal anchor -1..1 (def 0)" })),
		y: Type.Optional(Type.Number({ description: "text/image: NDC vertical anchor -1..1 (def 0)" })),
		alpha: Type.Optional(Type.Number({ description: "text/image: overlay opacity 0..1 (def 1)" })),
	},
	{ description: "Native Media3 GPU video effect" },
);

const StudioAudioFadeSpec = Type.Object(
	{
		startMs: Type.Number({ description: "Fade start timestamp in ms" }),
		durationMs: Type.Number({ description: "Fade duration in ms" }),
		mode: StringEnum(["in_linear", "out_linear", "in_equal_power", "out_equal_power"] as const, {
			description: "Media3 DefaultGainProvider fade curve",
		}),
	},
	{ description: "Audio gain fade span" },
);

const StudioAudioEffectSpec = Type.Object(
	{
		type: StringEnum(["skip_silence", "pitch", "channel_mix", "channel_map", "gain_curve"] as const, {
			description: "Official Media3 audio processor type",
		}),
		minSilenceMs: Type.Optional(Type.Number({ description: "skip_silence: min silence duration ms (def 150)" })),
		silenceRetentionRatio: Type.Optional(Type.Number({ description: "skip_silence: fraction of silence kept 0..1 (def 0.2)" })),
		maxSilenceToKeepMs: Type.Optional(Type.Number({ description: "skip_silence: max retained silence ms (def 2000)" })),
		minVolumePct: Type.Optional(Type.Number({ description: "skip_silence: muted floor percent 0..100 (def 10)" })),
		silenceThreshold: Type.Optional(Type.Number({ description: "skip_silence: 16-bit PCM threshold 1..32767 (def 1024)" })),
		pitch: Type.Optional(Type.Number({ description: "pitch: Sonic pitch factor 0.25..4.0 (def 1.0)" })),
		outputSampleRateHz: Type.Optional(Type.Number({ description: "pitch: optional Sonic resample Hz 8000..192000" })),
		mode: Type.Optional(StringEnum(["mono", "stereo", "pan", "matrix"] as const, { description: "channel_mix: mixing mode" })),
		pan: Type.Optional(Type.Number({ description: "channel_mix(pan): -1 left .. 0 center .. +1 right" })),
		inputChannels: Type.Optional(Type.Number({ description: "channel_mix(matrix): input channel count 1..8 (def 2)" })),
		outputChannels: Type.Optional(Type.Number({ description: "channel_mix(matrix): output channel count 1..8 (def 2)" })),
		matrix: Type.Optional(Type.Array(Type.Number(), { description: "channel_mix(matrix): flat row-major gains (in*out)" })),
		channels: Type.Optional(Type.Array(Type.Number(), { description: "channel_map: output channel indices (e.g. [0,0])" })),
		gain: Type.Optional(Type.Number({ description: "gain_curve: base linear gain 0..1.0 (def 1.0; use clip gain for boost >1.0)" })),
		fades: Type.Optional(Type.Array(StudioAudioFadeSpec, { description: "gain_curve: scheduled fade spans" })),
	},
	{ description: "Native Media3 audio processor" },
);

const StudioClipSpec = Type.Object(
	{
		id: Type.Optional(Type.String({ description: "Optional clip identifier" })),
		source: Type.String({ description: "Video/image path or content:// URI" }),
		isImage: Type.Optional(Type.Boolean({ description: "Force still image treatment" })),
		timelineStartMs: Type.Optional(Type.Number({ description: "Timeline start in ms (def sequential)" })),
		inMs: Type.Optional(Type.Number({ description: "Source trim start in ms (def 0)" })),
		outMs: Type.Optional(Type.Number({ description: "Source trim end in ms" })),
		durationMs: Type.Optional(Type.Number({ description: "Output duration in ms (def 3000 for images)" })),
		speed: Type.Optional(Type.Number({ description: "Constant speed 0.25..8.0 (def 1.0)" })),
		speedSegments: Type.Optional(Type.Array(StudioSpeedSegmentSpec, { description: "Variable speed curve segments" })),
		maintainPitch: Type.Optional(Type.Boolean({ description: "Keep original voice pitch during speed change (def true)" })),
		flattenSlowMotion: Type.Optional(Type.Boolean({ description: "Flatten 120/240fps slow-motion metadata (single untrimmed clip only)" })),
		muteAudio: Type.Optional(Type.Boolean({ description: "Strip clip native audio track" })),
		gain: Type.Optional(Type.Number({ description: "Clip audio linear gain 0..4.0 (def 1.0)" })),
		fadeInMs: Type.Optional(Type.Number({ description: "Clip audio fade-in ms" })),
		fadeOutMs: Type.Optional(Type.Number({ description: "Clip audio fade-out ms" })),
		rect: Type.Optional(StudioRectSpec),
		zIndex: Type.Optional(Type.Number({ description: "Overlay stack order for PiP/split-screen (def 0)" })),
		effects: Type.Optional(Type.Array(StudioVideoEffectSpec, { description: "Per-clip Media3 GPU effects" })),
		audioEffects: Type.Optional(Type.Array(StudioAudioEffectSpec, { description: "Per-clip Media3 audio processors" })),
	},
	{ description: "Video/image timeline clip" },
);

const StudioAudioTrackSpec = Type.Object(
	{
		id: Type.Optional(Type.String({ description: "Optional audio track identifier" })),
		source: Type.String({ description: "Audio path or content:// URI" }),
		timelineStartMs: Type.Optional(Type.Number({ description: "Timeline start in ms (def 0)" })),
		inMs: Type.Optional(Type.Number({ description: "Source trim start in ms (def 0)" })),
		outMs: Type.Optional(Type.Number({ description: "Source trim end in ms" })),
		durationMs: Type.Optional(Type.Number({ description: "Track output duration in ms" })),
		gain: Type.Optional(Type.Number({ description: "Track linear volume 0..4.0 (def 1.0)" })),
		fadeInMs: Type.Optional(Type.Number({ description: "Audio fade-in ms" })),
		fadeOutMs: Type.Optional(Type.Number({ description: "Audio fade-out ms" })),
		loop: Type.Optional(Type.Boolean({ description: "Loop track to fill timeline duration" })),
		autoDuck: Type.Optional(Type.Boolean({ description: "Auto-duck under foreground audio/speech" })),
		duckDb: Type.Optional(Type.Number({ description: "Duck attenuation dB -36..0 (def -14)" })),
		duckWindows: Type.Optional(
			Type.Array(Type.Array(Type.Number()), { description: "Explicit [[startMs, endMs], ...] duck windows" }),
		),
		audioEffects: Type.Optional(Type.Array(StudioAudioEffectSpec, { description: "Per-track Media3 audio processors" })),
	},
	{ description: "Background or overlay audio track" },
);

const StudioParams = Type.Object({
	action: StringEnum(["check", "still", "preview", "render", "pdf", "cache_clear"] as const, {
		description: "check=plan/lint, still=frame(s), preview=720p MP4, render=HW encode, pdf=PDF, cache_clear=clear LRU",
	}),
	html: Type.Optional(Type.String({ description: "Inline HyperFrames HTML document" })),
	htmlPath: Type.Optional(Type.String({ description: "Path to HyperFrames index.html or project directory" })),
	projectDir: Type.Optional(Type.String({ description: "HyperFrames project directory containing index.html" })),
	variables: Type.Optional(
		Type.Record(Type.String(), Type.String(), { description: "Template variable substitutions for {{key}}" }),
	),
	clips: Type.Optional(Type.Array(StudioClipSpec, { description: "Timeline video/image clips" })),
	audioTracks: Type.Optional(Type.Array(StudioAudioTrackSpec, { description: "Multi-track audio inputs" })),
	effects: Type.Optional(
		Type.Array(StudioVideoEffectSpec, { description: "Global Media3 GPU effects applied across output composition" }),
	),
	audioEffects: Type.Optional(
		Type.Array(StudioAudioEffectSpec, { description: "Global Media3 audio processors applied to final mix" }),
	),
	width: Type.Optional(Type.Number({ description: "Output width px (64..4096)" })),
	height: Type.Optional(Type.Number({ description: "Output height px (64..4096)" })),
	fps: Type.Optional(Type.Number({ description: "Output frame rate 1..120 (def 30)" })),
	durationMs: Type.Optional(Type.Number({ description: "Target composition duration in ms" })),
	backgroundColor: Type.Optional(Type.String({ description: "Canvas background hex color (def #000000)" })),
	timeMs: Type.Optional(Type.Number({ description: "still: single frame timestamp in ms (def 0)" })),
	timesMs: Type.Optional(Type.Array(Type.Number(), { description: "still: batch timestamps in ms (up to 60)" })),
	outputDir: Type.Optional(Type.String({ description: "still(timesMs): output directory for batch frames" })),
	quality: Type.Optional(
		StringEnum(["fast", "balanced", "high", "master"] as const, { description: "render: encoder preset (def balanced)" }),
	),
	imageQuality: Type.Optional(Type.Number({ description: "still: JPEG/WebP quality 10..100 (def 92)" })),
	targetSizeMb: Type.Optional(Type.Number({ description: "render: target file size MB with closed-loop retry" })),
	videoMime: Type.Optional(
		StringEnum(["auto", "h264", "h265", "hevc", "av1", "vp8", "vp9"] as const, { description: "render: video codec (def auto)" }),
	),
	audioMime: Type.Optional(
		StringEnum(["auto", "aac", "opus", "vorbis"] as const, { description: "render: audio codec (def auto)" }),
	),
	bitrate: Type.Optional(Type.Number({ description: "render: target video bitrate in bps" })),
	audioBitrate: Type.Optional(Type.Number({ description: "render: target audio bitrate in bps" })),
	hdrMode: Type.Optional(
		StringEnum(["auto", "keep", "tone_map", "tone_map_mediacodec"] as const, {
			description: "render: HDR policy (auto tone-maps when SDR effects/HTML exist)",
		}),
	),
	iFrameIntervalSec: Type.Optional(Type.Number({ description: "render: keyframe interval seconds 0.5..30" })),
	maxBFrames: Type.Optional(Type.Number({ description: "render: max B-frames 0..8" })),
	portraitEncoding: Type.Optional(Type.Boolean({ description: "render: encode portrait video natively without 90-deg rotation metadata" })),
	retainUltraHdr: Type.Optional(Type.Boolean({ description: "render: preserve HDR from Ultra HDR images on Android 14+ (HDR_MODE_KEEP_HDR)" })),
	resumeFromPath: Type.Optional(Type.String({ description: "render: prior partial MP4 path for Media3 Transformer.resume() (single-sequence MP4)" })),
	container: Type.Optional(
		StringEnum(["mp4", "fmp4", "m4a", "aac", "ogg", "webm", "wav"] as const, { description: "render: container (def mp4)" }),
	),
	format: Type.Optional(
		StringEnum(["png", "jpg", "webp"] as const, { description: "still: image format (def png; jpg when enableUltraHdr=true)" }),
	),
	enableUltraHdr: Type.Optional(Type.Boolean({ description: "still: extract Ultra HDR JPEG with Gainmap on Android 14+" })),
	layoutAudit: Type.Optional(Type.Boolean({ description: "check: run Blink layout/contrast audit on HTML (def true)" })),
	sync: Type.Optional(Type.Boolean({ description: "render/preview: wait synchronously instead of background job" })),
	verifyFrames: Type.Optional(Type.Number({ description: "render/preview: evenly spaced self-check frame count 1..6" })),
	verifyTimesMs: Type.Optional(
		Type.Array(Type.Number(), { description: "render/preview: explicit self-check timestamps in ms (up to 6)" }),
	),
	useCache: Type.Optional(Type.Boolean({ description: "render/preview: reuse 180MB segment LRU cache (def true)" })),
	inlineImage: Type.Optional(Type.Boolean({ description: "Attach still or verifyFrames inline as ImageContent (max 4)" })),
	outputPath: Type.Optional(Type.String({ description: "Custom output file path" })),
	saveToGallery: Type.Optional(Type.Boolean({ description: "render/preview: also publish output to Android Gallery" })),
	overwrite: Type.Optional(Type.Boolean({ description: "saveToGallery: replace existing app-owned entry (def true)" })),
	album: Type.Optional(Type.String({ description: "saveToGallery: destination album name" })),
	pageSize: Type.Optional(
		StringEnum(["a4", "letter", "legal", "a3", "a5"] as const, { description: "pdf: paper size (def a4)" }),
	),
	pageWidthPt: Type.Optional(Type.Number({ description: "pdf: custom page width in pt" })),
	pageHeightPt: Type.Optional(Type.Number({ description: "pdf: custom page height in pt" })),
	viewportWidth: Type.Optional(Type.Number({ description: "pdf: WebView layout viewport width px (def 1080)" })),
	landscape: Type.Optional(Type.Boolean({ description: "pdf: landscape orientation" })),
	marginMm: Type.Optional(Type.Number({ description: "pdf: page margin in mm" })),
	maxPages: Type.Optional(Type.Number({ description: "pdf: max page count" })),
});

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
	packageName: Type.Optional(Type.String({ description: "appops/permission: target package (omit on check for server)" })),
	appOp: Type.Optional(Type.String({ description: "appops: op name (e.g. RUN_IN_BACKGROUND, SYSTEM_ALERT_WINDOW)" })),
	mode: Type.Optional(
		StringEnum(["allow", "ignore", "deny", "default", "foreground"] as const, { description: "appops set: target mode" }),
	),
	permission: Type.Optional(Type.String({ description: "permission: Android permission (e.g. android.permission.DUMP)" })),
	service: Type.Optional(Type.String({ description: "services: binder service name to probe (e.g. package, activity)" })),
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
			description: "Browser action (snapshot returns ARIA refs e1/e2 across DOM, Shadow DOM, and same-origin iframes)",
		},
	),
	sessionId: Type.Optional(Type.String({ description: "Target tab ID (omit to use active tab)" })),
	url: Type.Optional(Type.String({ description: "open/download/cookies/request_user: target URL or local HTML path" })),
	headed: Type.Optional(Type.Boolean({ description: "open: request visible floating browser when on Chat screen" })),
	reason: Type.Optional(Type.String({ description: "request_user: short instruction shown to user (login/CAPTCHA/2FA)" })),
	html: Type.Optional(Type.String({ description: "open: inline HTML document" })),
	htmlPath: Type.Optional(Type.String({ description: "open: local HTML file path" })),
	script: Type.Optional(Type.String({ description: "eval: JS expression/body (awaits Promises; wakes on navigation)" })),
	ref: Type.Optional(Type.String({ description: "Element ref from snapshot (e.g. 'e5') for interaction/upload/download" })),
	selector: Type.Optional(Type.String({ description: "CSS selector (searches same-origin iframes; '>>>' pierces Shadow DOM)" })),
	targetRef: Type.Optional(Type.String({ description: "drag: destination element ref" })),
	targetSelector: Type.Optional(Type.String({ description: "drag: destination CSS selector" })),
	fromX: Type.Optional(Type.Number({ description: "drag: start X coordinate" })),
	fromY: Type.Optional(Type.Number({ description: "drag: start Y coordinate" })),
	toX: Type.Optional(Type.Number({ description: "drag: end X coordinate" })),
	toY: Type.Optional(Type.Number({ description: "drag: end Y coordinate" })),
	steps: Type.Optional(Type.Any({ description: "batch: up to 20 action objects [{action,...}]; drag: step count 4..40 (def 12)" })),
	bail: Type.Optional(Type.Boolean({ description: "batch: stop immediately on first failed step (def true)" })),
	tabAction: Type.Optional(StringEnum(["list", "new", "switch", "close"] as const, { description: "tab: list/new/switch/close browser tabs" })),
	targetSessionId: Type.Optional(Type.String({ description: "tab: target tab sessionId for switch/close" })),
	tabIndex: Type.Optional(Type.Number({ description: "tab: 0-based tab index for switch/close" })),
	fields: Type.Optional(Type.Array(FormFieldSpec, { description: "fill_form: batch list of fields to fill in one call" })),
	text: Type.Optional(Type.String({ description: "type: input text (inputs/contenteditable); select: visible label" })),
	slowly: Type.Optional(Type.Boolean({ description: "type: char-by-char key/input events for autocomplete/rich editors" })),
	value: Type.Optional(Type.String({ description: "select/storage: option value or storage item value" })),
	label: Type.Optional(Type.String({ description: "select: visible option label" })),
	key: Type.Optional(Type.String({ description: "press_key: key/chord (Enter, Escape, Shift+Enter, Control+a, F5); storage: item key" })),
	nativeKey: Type.Optional(Type.Boolean({ description: "press_key: dispatch real Android KeyEvent (isTrusted=true, def true)" })),
	submit: Type.Optional(Type.Boolean({ description: "type/fill_form: press Enter / submit form after filling" })),
	doubleClick: Type.Optional(Type.Boolean({ description: "click: dispatch double-click" })),
	force: Type.Optional(Type.Boolean({ description: "click: bypass occlusion hit-test guard" })),
	x: Type.Optional(Type.Number({ description: "click/scroll: X coordinate (viewport CSS px or image px)" })),
	y: Type.Optional(Type.Number({ description: "click/scroll: Y coordinate (viewport CSS px or image px)" })),
	coordSpace: Type.Optional(
		StringEnum(["viewport", "image"] as const, {
			description: "click/drag: 'viewport' CSS px (def) or 'image' px from last screenshot",
		}),
	),
	nativeTouch: Type.Optional(Type.Boolean({ description: "click/drag: real Android MotionEvent touch (auto for cross-origin iframes)" })),
	deltaX: Type.Optional(Type.Number({ description: "scroll: relative horizontal px (or inner container if ref/selector given)" })),
	deltaY: Type.Optional(Type.Number({ description: "scroll: relative vertical px (or inner container if ref/selector given)" })),
	position: Type.Optional(StringEnum(["top", "bottom"] as const, { description: "scroll: jump to top or bottom" })),
	file: Type.Optional(Type.String({ description: "upload: single local file path to attach" })),
	files: Type.Optional(Type.Array(Type.String(), { description: "upload: one or more local file paths to attach" })),
	saveToPublicDownload: Type.Optional(Type.Boolean({ description: "download: also mirror to /sdcard/Download (primary copy goes to workspace/downloads)" })),
	downloadAction: Type.Optional(StringEnum(["list", "cancel", "export", "clear"] as const, { description: "downloads: list (def), cancel active, export to /sdcard/Download, or clear" })),
	downloadId: Type.Optional(Type.String({ description: "downloads: target dl_... ID for cancel/export" })),
	waitForLatest: Type.Optional(Type.Boolean({ description: "downloads: wait for latest in-flight download to finish" })),
	dialogAction: Type.Optional(StringEnum(["accept", "dismiss"] as const, { description: "handle_dialog: accept or dismiss next JS dialog" })),
	promptText: Type.Optional(Type.String({ description: "handle_dialog: reply text for window.prompt()" })),
	persistent: Type.Optional(Type.Boolean({ description: "handle_dialog: keep policy active for multiple dialogs (def false)" })),
	storageType: Type.Optional(StringEnum(["local", "session"] as const, { description: "storage: localStorage (def) or sessionStorage" })),
	storageAction: Type.Optional(StringEnum(["get", "set", "remove", "clear"] as const, { description: "storage: operation" })),
	entries: Type.Optional(Type.Record(Type.String(), Type.String(), { description: "storage(set): batch key/value pairs" })),
	stateAction: Type.Optional(StringEnum(["export", "import"] as const, { description: "state: export/import multi-origin cookies + storage" })),
	statePath: Type.Optional(Type.String({ description: "state: workspace JSON file path to save or load auth state" })),
	origins: Type.Optional(Type.Array(Type.String(), { description: "state(export): extra origin URLs to include in cookie export" })),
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
	ignoreHttpsErrors: Type.Optional(Type.Boolean({ description: "open: allow self-signed HTTPS certs on non-local hosts (localhost/LAN auto)" })),
	waitForSelector: Type.Optional(Type.String({ description: "open/wait: wait until CSS selector appears (pierces Shadow/iframes)" })),
	waitForSelectorGone: Type.Optional(Type.String({ description: "wait: wait until CSS selector disappears or hides" })),
	waitForText: Type.Optional(Type.String({ description: "wait: wait until page or iframe text contains string" })),
	waitForTextGone: Type.Optional(Type.String({ description: "wait: wait until text disappears from page" })),
	waitForUrl: Type.Optional(Type.String({ description: "wait: wait until URL contains string" })),
	networkIdleMs: Type.Optional(Type.Number({ description: "wait: wait until loaded and network quiet for N ms" })),
	waitMs: Type.Optional(Type.Number({ description: "Extra settle delay ms after action" })),
	timeoutMs: Type.Optional(Type.Number({ description: "Timeout ms (eval 20s, wait 10s, download 60s..300s, request_user 180s)" })),
	width: Type.Optional(Type.Number({ description: "open: viewport width px (def 1280)" })),
	height: Type.Optional(Type.Number({ description: "open: viewport height px (def 800)" })),
	hardware: Type.Optional(Type.Boolean({ description: "open: hardware VirtualDisplay rendering (def true)" })),
	isolatedProfile: Type.Optional(Type.Boolean({ description: "open: ephemeral profile instead of shared login profile" })),
	blockMedia: Type.Optional(Type.Boolean({ description: "open: block image/font/video subresources" })),
	blockUrls: Type.Optional(Type.Array(Type.String(), { description: "open: URL substrings to block" })),
	darkMode: Type.Optional(Type.Boolean({ description: "open: algorithmic dark mode" })),
	initScript: Type.Optional(Type.String({ description: "open: JS injected at document_start" })),
	annotate: Type.Optional(Type.Boolean({ description: "screenshot: overlay Set-of-Mark [e1] badges + return tree" })),
	scope: Type.Optional(StringEnum(["auto", "all", "viewport"] as const, { description: "snapshot: auto (active modal if open), all, or viewport" })),
	query: Type.Optional(Type.String({ description: "snapshot: case-insensitive keyword filter on interactive elements" })),
	role: Type.Optional(Type.String({ description: "snapshot: filter elements by ARIA role (e.g. button, link, textbox)" })),
	includeOccluded: Type.Optional(Type.Boolean({ description: "snapshot: include elements occluded by overlays/modals (def false)" })),
	diff: Type.Optional(Type.Boolean({ description: "snapshot: return only +/- tree changes since previous snapshot" })),
	includeText: Type.Optional(Type.Boolean({ description: "snapshot: include visible text excerpt (def true; false on diff)" })),
	viewportOnly: Type.Optional(Type.Boolean({ description: "snapshot: shorthand for scope='viewport'" })),
	maxElements: Type.Optional(Type.Number({ description: "snapshot/annotate: max interactive elements (def 150)" })),
	maxChars: Type.Optional(Type.Number({ description: "snapshot: max page text chars (def 4000)" })),
	fullPage: Type.Optional(Type.Boolean({ description: "screenshot: capture stitched full-page image" })),
	maxHeight: Type.Optional(Type.Number({ description: "screenshot(fullPage): max height px" })),
	headers: Type.Optional(Type.Record(Type.String(), Type.String(), { description: "open/route: extra HTTP headers (inherited by downloads)" })),
	userAgent: Type.Optional(Type.String({ description: "open: def desktop Chrome; 'mobile' for Mobile Chrome; or custom UA" })),
	includeHtml: Type.Optional(Type.Boolean({ description: "extract: include outerHTML" })),
	maxLinks: Type.Optional(Type.Number({ description: "extract: max extracted links (def 200)" })),
	filter: Type.Optional(Type.String({ description: "network/console: substring filter" })),
	requestId: Type.Optional(Type.String({ description: "network: inspect headers, requestBody, and 64KB response body of req_N" })),
	includeBodies: Type.Optional(Type.Boolean({ description: "network: inline response bodies in list (def false; prefer requestId)" })),
	clear: Type.Optional(Type.Boolean({ description: "type: clear first (def true); network/console/cookies/downloads/handle_dialog/route/storage: clear entries" })),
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

function writeOverflowTempFile(prefix: string, content: string): string | null {
	try {
		const rand = Math.random().toString(36).slice(2, 8);
		const filePath = join(tmpdir(), `pi-${prefix}-${Date.now()}-${rand}.json`);
		writeFileSync(filePath, content, "utf8");
		return filePath;
	} catch {
		return null;
	}
}

function formatJsonResult(data: unknown, prefix = "tool"): { text: string; truncated: boolean } {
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
	const savedPath = writeOverflowTempFile(prefix, pretty);
	const outBytes = t.outputBytes || Buffer.byteLength(content, "utf8");
	const savedHint = savedPath ? ` Full output saved to: ${savedPath}` : "";
	const notice = `\n\n[Output truncated: ${t.outputLines} of ${t.totalLines} lines (${formatSize(outBytes)} of ${formatSize(t.totalBytes)}).${savedHint}]`;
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
	prefix = "tool",
) {
	const content: Array<{ type: "text"; text: string } | InlineImageContent> = [
		{ type: "text", text: formatJsonResult(payload, prefix).text },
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
		description:
			"Browse Android gallery/albums, inspect media/EXIF/XMP, extract thumbnails/frames/strips, and run single-pass video/audio analysis. Actions: browse, list, stats, albums, thumbnail, inspect, analyze, frames, strip, contact_sheet, scene_cuts, scan, analyze_audio, exif, import, save. Output is truncated to 50KB / 2000 lines (full output saved to a temp file).",
		promptSnippet:
			"Browse gallery (browse/list/stats/albums/thumbnail), inspect media/EXIF, single-pass analyze video+audio, extract frames/strips/contact sheets, detect cuts/anomalies, import or save",
		promptGuidelines: [
			'Use media_library(action="browse", inlineImage=true) (1..36 visual items, 1:1 numbered tileIndex) or action="list" + action="contact_sheet"(sources=[...]) to visually scan multiple gallery items in one call; avoid issuing parallel strip calls across multiple videos.',
			'Use media_library(action="analyze", inlineImage=true) to get metadata, timeline strip, scene cuts, and BS.1770-5 audio metrics for a single video in one call (single-pass GPU <=2 min, fast keyframe sampling >2 min), and action="thumbnail" for instant gallery previews.',
		],
		namespace: MEDIA_NAMESPACE,
		exposure: "direct",
		defaultActive: initial.has("media_library"),
		annotations: { readOnlyHint: false, destructiveHint: false, openWorldHint: false },
		parameters: MediaLibraryParams,
		outputSchema: MediaOutputSchema,
		prepareArguments(raw) {
			if (!raw || typeof raw !== "object") return raw as Static<typeof MediaLibraryParams>;
			const obj = normalizePathFields(raw as Record<string, unknown>, ["source", "destPath", "outputPath", "outputDir"]);
			if (Array.isArray(obj.sources)) {
				obj.sources = obj.sources.map((s) => stripAtPrefix(s));
			}
			if (Array.isArray(obj.items)) {
				obj.items = obj.items.map((it) =>
					it && typeof it === "object" ? normalizePathFields(it as Record<string, unknown>, ["source"]) : it,
				);
			}
			if (obj.action === "scene_cuts" && obj.inlineImage === true && obj.contactSheet === undefined) {
				obj.contactSheet = true;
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
			const target = batchTag ?? args?.source ?? args?.query ?? args?.album ?? args?.type ?? "";
			const line = `${theme.bold("media_library")} ${theme.fg("accent", action)}${target ? ` ${theme.fg("muted", String(target).slice(0, 60))}` : ""}`;
			return textComponent([line]);
		},
		renderResult(result, opts, theme) {
			const d = (result.details ?? {}) as Record<string, unknown>;
			let summary = theme.fg("muted", "ok");
			if (d.mode === "browse" && Array.isArray(d.items)) {
				const sheet = d.path ? ` → ${d.path}` : "";
				summary = theme.fg("success", `Browsed ${d.items.length} item(s)${sheet}`);
			} else if (d.mode === "unified_analyze") {
				const parts: string[] = [];
				if (typeof d.durationMs === "number" && d.durationMs > 0) parts.push(`${(d.durationMs / 1000).toFixed(1)}s`);
				const cuts = d.sceneCuts as Record<string, unknown> | undefined;
				if (cuts && typeof cuts.totalShots === "number") parts.push(`${cuts.totalShots} shots`);
				const aud = d.audio as Record<string, unknown> | undefined;
				if (aud && typeof aud.integratedLufs === "number") parts.push(`${aud.integratedLufs.toFixed(1)} LUFS`);
				if (aud && typeof aud.bpm === "number" && aud.bpm > 0) parts.push(`${aud.bpm} BPM`);
				const sheet = d.path ? ` → ${d.path}` : "";
				summary = theme.fg("success", `Analyzed${parts.length ? ` (${parts.join(" · ")})` : ""}${sheet}`);
			} else if (d.mode === "thumbnail_batch" && Array.isArray(d.thumbnails)) {
				summary = theme.fg("success", `${d.succeeded ?? d.thumbnails.length}/${d.thumbnails.length} thumbnail(s)`);
			} else if (typeof d.totalCount === "number" && typeof d.imageCount === "number") {
				const size = formatBytesShort(d.totalSizeBytes);
				summary = theme.fg("muted", `${d.totalCount} items (${d.imageCount} img · ${d.videoCount ?? 0} vid · ${d.audioCount ?? 0} aud${size ? ` · ${size}` : ""})`);
			} else if (typeof d.integratedLufs === "number") {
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
			if (signal?.aborted) throw new Error("Cancelled");
			const endpointMap: Record<string, string> = {
				list: "/app/media/list",
				browse: "/app/media/browse",
				thumbnail: "/app/media/thumbnail",
				stats: "/app/media/stats",
				albums: "/app/media/albums",
				inspect: "/app/media/inspect",
				analyze: "/app/media/analyze",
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
				} else if (params.action === "thumbnail") {
					if (Array.isArray(payload.thumbnails)) {
						for (const entry of (payload.thumbnails as Array<Record<string, unknown>>).slice(0, 4)) {
							if (typeof entry.path === "string") candidatePaths.push(entry.path);
						}
					} else if (typeof payload.path === "string") {
						candidatePaths.push(payload.path);
					}
				} else if (
					(params.action === "browse" ||
						params.action === "analyze" ||
						params.action === "strip" ||
						params.action === "contact_sheet" ||
						params.action === "scene_cuts") &&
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
			return buildResultWithImages(payload, images, "media_library");
		},
	});

	pi.registerTool({
		name: "studio",
		label: "Media Studio",
		description:
			"Validate, preview, or hardware-render Media3 video/audio timelines with native GPU/audio effects and HyperFrames HTML compositions. Actions: check, still, preview, render, pdf, cache_clear. Output is truncated to 50KB / 2000 lines (full output saved to a temp file).",
		promptSnippet:
			"Validate, preview, or hardware-render Media3 timelines (GPU effects, audio processors, speed curves) and HyperFrames HTML compositions",
		promptGuidelines: [
			"Use studio with clips/audioTracks, native Media3 GPU effects (crop, scale_rotate, lanczos, brightness, contrast, hsl, rgb, filter, lut, blur, blur_bg, alpha, fps, text, image), audioEffects (skip_silence, pitch, channel_mix, channel_map, gain_curve), and speedSegments for fast Tier 0/1 hardware edits.",
			"Use studio with HyperFrames HTML/CSS/SVG/GSAP/Lottie/WebGL (htmlPath/projectDir, offline pimedia CLI on PATH) only when animated graphics, rich captions, or custom shaders are needed.",
			'Use studio(action="check") before rendering to validate assets, effects, and tier; inspect results via studio(action="still") or verifyFrames=3 with inlineImage=true.',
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
			const obj = normalizePathFields(raw as Record<string, unknown>, ["htmlPath", "projectDir", "outputPath", "outputDir", "resumeFromPath"]);
			const normalizeEffects = (arr: unknown) =>
				Array.isArray(arr)
					? arr.map((e) => (e && typeof e === "object" ? normalizePathFields(e as Record<string, unknown>, ["path"]) : e))
					: arr;
			if (Array.isArray(obj.effects)) obj.effects = normalizeEffects(obj.effects);
			if (Array.isArray(obj.clips)) {
				obj.clips = obj.clips.map((c) => {
					if (!c || typeof c !== "object") return c;
					const clip = normalizePathFields(c as Record<string, unknown>, ["source"]);
					if (Array.isArray(clip.effects)) clip.effects = normalizeEffects(clip.effects);
					return clip;
				});
			}
			if (Array.isArray(obj.audioTracks)) {
				obj.audioTracks = obj.audioTracks.map((t) =>
					t && typeof t === "object" ? normalizePathFields(t as Record<string, unknown>, ["source"]) : t,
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
			} else if (Array.isArray(d.frames) && d.outputDir) {
				summary = theme.fg("success", `${d.frames.length} still(s) → ${String(d.outputDir)}`);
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
			if (signal?.aborted) throw new Error("Cancelled");
			const action = params.action;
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

			const reqTimeoutMs = params.sync === true
				? computeRenderMaxWaitMs(params.durationMs)
				: action === "still" || action === "pdf"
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
						for (const fr of (payload.frames as Array<Record<string, unknown>>).slice(0, 4)) {
							if (typeof fr?.path === "string") candidatePaths.push(fr.path);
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
			return buildResultWithImages(payload, images, "studio");
		},
	});

	pi.registerTool({
		name: "android_shizuku",
		label: "Shizuku Shell",
		description:
			"Run privileged Android ADB/root commands and OS administration via dual-engine Shizuku. Supports exec, status, packages, prop, settings, appops, permission, services, rebind, and unbind with automatic remote_process failover. Output is truncated to 50KB / 2000 lines (full output saved to a temp file).",
		promptSnippet:
			"Run privileged Android ADB/root shell commands, manage settings/appops/permissions, probe system services, packages, and props via Shizuku",
		promptGuidelines: [
			"Use android_shizuku only for Android OS operations needing ADB/root privileges; prefer structured actions (packages, prop, settings, appops, permission, services, status) over raw exec when they cover the task.",
			'android_shizuku automatically fails over from UserService to direct server remote_process when OEM ROMs block UserService; call android_shizuku(action="rebind") only to explicitly retry UserService binding.',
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
			if (signal?.aborted) throw new Error("Cancelled");
			const action = params.action ?? "exec";
			const payload = params as unknown as Record<string, unknown>;
			if (action === "status") {
				const res = await bridgeCall<Record<string, unknown>>("/app/shizuku/status", {}, signal, 10_000);
				return buildResultWithImages(res, [], "android_shizuku");
			}
			if (action === "rebind") {
				const res = await bridgeCall<Record<string, unknown>>("/app/shizuku/rebind", {}, signal, 15_000);
				return buildResultWithImages(res, [], "android_shizuku");
			}
			if (action === "unbind") {
				const res = await bridgeCall<Record<string, unknown>>("/app/shizuku/unbind", {}, signal, 10_000);
				return buildResultWithImages(res, [], "android_shizuku");
			}
			if (action === "packages") {
				const res = await bridgeCall<Record<string, unknown>>("/app/shizuku/packages", payload, signal, 20_000);
				return buildResultWithImages(res, [], "android_shizuku");
			}
			if (action === "prop") {
				const res = await bridgeCall<Record<string, unknown>>("/app/shizuku/prop", payload, signal, 10_000);
				return buildResultWithImages(res, [], "android_shizuku");
			}
			if (action === "settings") {
				const res = await bridgeCall<Record<string, unknown>>("/app/shizuku/settings", payload, signal, 15_000);
				return buildResultWithImages(res, [], "android_shizuku");
			}
			if (action === "appops") {
				const res = await bridgeCall<Record<string, unknown>>("/app/shizuku/appops", payload, signal, 15_000);
				return buildResultWithImages(res, [], "android_shizuku");
			}
			if (action === "permission") {
				const res = await bridgeCall<Record<string, unknown>>("/app/shizuku/permission", payload, signal, 15_000);
				return buildResultWithImages(res, [], "android_shizuku");
			}
			if (action === "services") {
				const res = await bridgeCall<Record<string, unknown>>("/app/shizuku/services", payload, signal, 15_000);
				return buildResultWithImages(res, [], "android_shizuku");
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
				return buildResultWithImages(jobPayload, [], "android_shizuku");
			}
			return buildResultWithImages(res, [], "android_shizuku");
		},
	});

	pi.registerTool({
		name: "web_browser",
		label: "Built-in Browser",
		description:
			"Control the built-in Chromium browser (headless or live floating view, up to 6 tabs) via semantic ARIA refs. Supports open, snapshot/diff, click/hover/check/type/fill_form/select/press_key/drag/scroll/wait/batch, eval, streaming download/upload, dialogs, network/console/cookies/storage/state/route/offline, SoM screenshots, PDF, and request_user handoff. Output is truncated to 50KB / 2000 lines (full output saved to a temp file).",
		promptSnippet: "Control built-in Chromium browser (open, ARIA ref snapshot/diff, click/type/fill_form/select/press_key/drag/wait/batch/tab, streaming download/upload, dialog/storage/state/route/network/console/offline, SoM screenshot, PDF, request_user)",
		promptGuidelines: [
			'With web_browser, call action="snapshot" after open/navigation for compact ARIA refs (e1, e2...; auto-scopes to active modals and hides occluded elements; pass scope="all", role=..., query=..., or diff=true), then act via ref in click/hover/check/uncheck/type/fill_form/select/press_key/drag/upload or chain up to 20 steps with action="batch".',
			'With web_browser, all downloads stream directly to workspace/downloads (readable path/hostPath, no 100MB cap, supports HTTP/blob/data + cancel/export via downloads); use network(requestId="req_N") for full 64KB API response bodies and tab(tabAction="list|new|switch|close") for multi-tab workflows.',
			'With web_browser, check post-action feedback (urlChanged, modalActive, occludedBy, stale_ref, openedTabId, newDownloads), use screenshot(annotate=true, inlineImage=true) for visual/canvas grounding, request_user immediately for login/2FA/CAPTCHA, and action="close" when finished.',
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
			if (signal?.aborted) throw new Error("Cancelled");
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
			return buildResultWithImages(res, images, "web_browser");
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
