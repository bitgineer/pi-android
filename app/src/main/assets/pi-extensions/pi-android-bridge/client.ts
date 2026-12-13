/**
 * Thin authenticated HTTP client for the Android local media, GPU & Shizuku bridge (127.0.0.1:3175).
 * Reads `device-bridge.json` (with 0-HTTP cold-start `usableCapabilities` snapshot),
 * provides structured error mapping, async job polling with real AbortSignal cancellation,
 * and bounded inline ImageContent loading for multimodal tools.
 */
import { readFile, stat } from "node:fs/promises";
import { homedir } from "node:os";
import { extname, join } from "node:path";

export interface BridgeConfig {
	port: number;
	token: string;
	extensionEnabled?: boolean;
	usableCapabilities?: string[];
	skillsDir?: string;
	skillPaths?: string[];
}

export interface BridgeCapability {
	id: string;
	title: string;
	summary: string;
	enabled: boolean;
	enabledForSession: boolean;
	usable: boolean;
	reason: string | null;
}

export interface BridgeHealth {
	ok: boolean;
	version: number;
	sdkInt: number;
	agslSupported: boolean;
	mediaReadGranted: boolean;
	mediaFullGranted?: boolean;
	shizuku?: Record<string, unknown>;
	workspace: string;
	capabilities: BridgeCapability[];
}

export interface JobStatus {
	jobId: string;
	kind: string;
	status: "queued" | "running" | "completed" | "failed" | "cancelled";
	progress: number;
	stage: string;
	output?: Record<string, unknown>;
	error?: string;
	errorDetails?: Record<string, unknown>;
	updatedAtMs?: number;
}

export interface InlineImageContent {
	type: "image";
	data: string;
	mimeType: string;
}

export class BridgeError extends Error {
	constructor(
		public readonly code: string,
		message: string,
		public readonly hint?: string,
		public readonly retryable?: boolean,
		public readonly stage?: string,
		public readonly details?: Record<string, unknown>,
	) {
		const tag = stage ? `[${code}/${stage}]` : `[${code}]`;
		const retrySuffix = retryable ? " (retryable)" : "";
		const parts = [`${tag}${retrySuffix} ${message}`];
		if (hint) parts.push(`Hint: ${hint}`);
		if (details && Object.keys(details).length > 0) {
			const compact = JSON.stringify(details);
			if (compact && compact.length <= 600) parts.push(`Details: ${compact}`);
		}
		super(parts.join("\n"));
		this.name = "BridgeError";
	}
}

const CANDIDATE_PATHS = (): string[] => {
	const paths: string[] = [];
	if (process.env.PI_ANDROID_BRIDGE_FILE) paths.push(process.env.PI_ANDROID_BRIDGE_FILE);
	if (process.env.PI_CODING_AGENT_DIR) paths.push(join(process.env.PI_CODING_AGENT_DIR, "device-bridge.json"));
	paths.push(
		join(homedir(), ".pi", "agent", "device-bridge.json"),
		join(homedir(), ".pi", "device-bridge.json"),
	);
	return paths;
};

let cachedConfig: BridgeConfig | null = null;

export async function readBridgeConfig(forceRefresh = false): Promise<BridgeConfig | null> {
	if (cachedConfig && !forceRefresh) return cachedConfig;
	for (const path of CANDIDATE_PATHS()) {
		try {
			const raw = await readFile(path, "utf8");
			const parsed = JSON.parse(raw) as Partial<BridgeConfig>;
			if (parsed.extensionEnabled === false) {
				cachedConfig = {
					port: typeof parsed.port === "number" ? parsed.port : 3175,
					token: "",
					extensionEnabled: false,
					usableCapabilities: [],
					skillsDir: typeof parsed.skillsDir === "string" ? parsed.skillsDir : undefined,
					skillPaths: [],
				};
				return cachedConfig;
			}
			if (typeof parsed.port === "number" && typeof parsed.token === "string" && parsed.token.length > 0) {
				cachedConfig = {
					port: parsed.port,
					token: parsed.token,
					extensionEnabled:
						typeof parsed.extensionEnabled === "boolean" ? parsed.extensionEnabled : true,
					usableCapabilities: Array.isArray(parsed.usableCapabilities)
						? parsed.usableCapabilities.map(String)
						: undefined,
					skillsDir: typeof parsed.skillsDir === "string" ? parsed.skillsDir : undefined,
					skillPaths: Array.isArray(parsed.skillPaths)
						? parsed.skillPaths.map(String).filter((s) => s.length > 0)
						: undefined,
				};
				return cachedConfig;
			}
		} catch {
			// Try next candidate path.
		}
	}
	cachedConfig = null;
	return null;
}

export async function loadInitialUsableCapabilities(): Promise<Set<string> | undefined> {
	const cfg = await readBridgeConfig(true);
	if (!cfg) return undefined;
	if (cfg.extensionEnabled === false) return new Set();
	if (!Array.isArray(cfg.usableCapabilities)) return undefined;
	return new Set(cfg.usableCapabilities);
}

export async function loadCurrentSkillPaths(): Promise<string[]> {
	const cfg = await readBridgeConfig(true);
	if (cfg?.extensionEnabled === false) return [];
	return Array.isArray(cfg?.skillPaths) ? cfg.skillPaths : [];
}

const IMAGE_MIME_MAP: Record<string, string> = {
	".png": "image/png",
	".jpg": "image/jpeg",
	".jpeg": "image/jpeg",
	".webp": "image/webp",
	".gif": "image/gif",
};

export interface InlineImageLoadResult {
	image: InlineImageContent | null;
	skipReason?: string;
}

/**
 * Loads a rendered/captured image from guest path into an official Pi `ImageContent` block
 * when under `maxBytes` (default 2 MiB), returning an explicit `skipReason` when skipped.
 */
export async function loadInlineImageWithReason(
	filePath: string | undefined,
	maxBytes = 2 * 1024 * 1024,
): Promise<InlineImageLoadResult> {
	if (!filePath || typeof filePath !== "string") {
		return { image: null, skipReason: "missing image output path" };
	}
	const ext = extname(filePath).toLowerCase();
	const mimeType = IMAGE_MIME_MAP[ext];
	if (!mimeType) {
		return { image: null, skipReason: `unsupported inline image format '${ext || "(none)"}' (${filePath})` };
	}
	try {
		const info = await stat(filePath);
		if (!info.isFile()) {
			return { image: null, skipReason: `not a regular file (${filePath})` };
		}
		if (info.size <= 0) {
			return { image: null, skipReason: `empty image file (${filePath})` };
		}
		if (info.size > maxBytes) {
			const mb = (info.size / (1024 * 1024)).toFixed(2);
			const limitMb = (maxBytes / (1024 * 1024)).toFixed(1);
			return {
				image: null,
				skipReason: `image too large to inline (${mb} MiB > ${limitMb} MiB limit): ${filePath}; use format="jpg" or smaller width/quality to inline`,
			};
		}
		const buf = await readFile(filePath);
		return {
			image: {
				type: "image",
				data: buf.toString("base64"),
				mimeType,
			},
		};
	} catch (err) {
		const msg = err instanceof Error ? err.message : String(err);
		return { image: null, skipReason: `failed to read inline image (${filePath}): ${msg}` };
	}
}

/**
 * Loads a rendered/captured image from guest path into an official Pi `ImageContent` block
 * when under `maxBytes` (default 2 MiB) so multimodal models can inspect renders in one turn.
 */
export async function loadInlineImageContent(
	filePath: string | undefined,
	maxBytes = 2 * 1024 * 1024,
): Promise<InlineImageContent | null> {
	const res = await loadInlineImageWithReason(filePath, maxBytes);
	return res.image;
}

function abortableSleep(ms: number, signal?: AbortSignal): Promise<void> {
	if (signal?.aborted) return Promise.resolve();
	return new Promise((resolve) => {
		const onAbort = () => {
			clearTimeout(timer);
			resolve();
		};
		const timer = setTimeout(() => {
			signal?.removeEventListener("abort", onAbort);
			resolve();
		}, ms);
		signal?.addEventListener("abort", onAbort, { once: true });
	});
}

export async function bridgeCall<T = Record<string, unknown>>(
	endpoint: string,
	body?: Record<string, unknown>,
	signal?: AbortSignal,
	timeoutMs = 30_000,
): Promise<T> {
	if (signal?.aborted) {
		throw new BridgeError("CANCELLED", `Request cancelled (${endpoint}).`);
	}
	const cfg = await readBridgeConfig();
	if (!cfg) {
		throw new BridgeError("BRIDGE_DOWN", "Android local bridge config not found.", undefined, true);
	}

	let timedOut = false;
	const run = async (c: BridgeConfig): Promise<Response> => {
		const controller = new AbortController();
		timedOut = false;
		const timer = setTimeout(() => {
			timedOut = true;
			controller.abort();
		}, timeoutMs);
		const onAbort = () => controller.abort();
		signal?.addEventListener("abort", onAbort, { once: true });
		try {
			return await fetch(`http://127.0.0.1:${c.port}${endpoint}`, {
				method: "POST",
				headers: {
					"Content-Type": "application/json",
					Authorization: `Bearer ${c.token}`,
				},
				body: JSON.stringify(body ?? {}),
				signal: controller.signal,
			});
		} finally {
			clearTimeout(timer);
			signal?.removeEventListener("abort", onAbort);
		}
	};

	let res: Response;
	try {
		res = await run(cfg);
		if (res.status === 401) {
			const fresh = await readBridgeConfig(true);
			if (fresh && fresh.token !== cfg.token) {
				res = await run(fresh);
			}
		}
	} catch (error) {
		if (signal?.aborted) {
			throw new BridgeError("CANCELLED", `Request cancelled (${endpoint}).`);
		}
		if (timedOut) {
			throw new BridgeError("TIMEOUT", `Android bridge request timed out after ${timeoutMs}ms (${endpoint}).`, undefined, true);
		}
		const msg = error instanceof Error ? error.message : String(error);
		throw new BridgeError("BRIDGE_DOWN", `Failed to reach Android bridge (${endpoint}): ${msg}`, undefined, true);
	}

	const text = await res.text();
	let data: Record<string, unknown>;
	try {
		data = text ? (JSON.parse(text) as Record<string, unknown>) : {};
	} catch {
		throw new BridgeError("ERROR", `Invalid bridge JSON (${res.status}): ${text.slice(0, 200)}`);
	}

	if (!res.ok || data.ok === false) {
		const code = typeof data.code === "string" ? data.code : `HTTP_${res.status}`;
		const reason = typeof data.reason === "string" ? data.reason : typeof data.error === "string" ? data.error : text;
		const hint = typeof data.hint === "string" ? data.hint : undefined;
		const retryable = typeof data.retryable === "boolean" ? data.retryable : undefined;
		const stage = typeof data.stage === "string" ? data.stage : undefined;
		const details = data.details && typeof data.details === "object" && !Array.isArray(data.details)
			? (data.details as Record<string, unknown>)
			: undefined;
		throw new BridgeError(code, reason || `Bridge error ${res.status}`, hint, retryable, stage, details);
	}
	return data as T;
}

export async function bridgeHealth(signal?: AbortSignal): Promise<BridgeHealth | null> {
	try {
		return await bridgeCall<BridgeHealth>("/app/health", {}, signal, 2_500);
	} catch {
		return null;
	}
}

/** Computes stall timeout budget for media/render jobs; active progress extends the deadline up to hardCapMs. */
export function computeRenderMaxWaitMs(durationMs?: number): number {
	const base = 10 * 60 * 1000;
	if (typeof durationMs !== "number" || !Number.isFinite(durationMs) || durationMs <= 0) {
		return base;
	}
	return Math.min(30 * 60 * 1000, Math.max(base, Math.round(durationMs * 2 + 120_000)));
}

export async function waitForJob(
	jobId: string,
	options: {
		signal?: AbortSignal;
		onProgress?: (status: JobStatus) => void;
		pollMs?: number;
		/** Maximum time allowed without any progress/stage advance before treating the job as stalled. */
		maxWaitMs?: number;
		/** Absolute upper bound even if progress keeps advancing (default 2 hours). */
		hardCapMs?: number;
	} = {},
): Promise<JobStatus> {
	const fixedPollMs = options.pollMs;
	const stallTimeoutMs = options.maxWaitMs ?? 10 * 60 * 1000;
	const hardCapMs = options.hardCapMs ?? Math.max(2 * 60 * 60 * 1000, stallTimeoutMs * 2);
	const startNow = Date.now();
	const hardDeadline = startNow + hardCapMs;
	let stallDeadline = Math.min(hardDeadline, startNow + stallTimeoutMs);
	let lastProgress = -1;
	let lastStage = "";
	let lastUpdatedAtMs = -1;

	const cancelRemote = async (): Promise<void> => {
		await bridgeCall("/app/jobs/cancel", { jobId }, undefined, 5_000).catch(() => {});
	};

	while (Date.now() < stallDeadline) {
		if (options.signal?.aborted) {
			await cancelRemote();
			throw new BridgeError("CANCELLED", `Job ${jobId} cancelled.`);
		}
		let status: JobStatus;
		try {
			status = await bridgeCall<JobStatus>("/app/jobs/status", { jobId }, options.signal, 10_000);
		} catch (error) {
			if (options.signal?.aborted || (error instanceof BridgeError && error.code === "CANCELLED")) {
				await cancelRemote();
				throw new BridgeError("CANCELLED", `Job ${jobId} cancelled.`);
			}
			throw error;
		}
		const updatedAtMs = typeof status.updatedAtMs === "number" ? status.updatedAtMs : -1;
		const advanced =
			status.progress !== lastProgress ||
			status.stage !== lastStage ||
			(updatedAtMs > 0 && updatedAtMs !== lastUpdatedAtMs);
		if (advanced) {
			stallDeadline = Math.min(hardDeadline, Date.now() + stallTimeoutMs);
			lastUpdatedAtMs = updatedAtMs;
		}
		if (status.progress !== lastProgress || status.stage !== lastStage) {
			lastProgress = status.progress;
			lastStage = status.stage;
			options.onProgress?.(status);
		}
		if (status.status === "completed") return status;
		if (status.status === "failed") {
			const ed = status.errorDetails;
			const code = typeof ed?.code === "string" ? ed.code : "ERROR";
			const stage = typeof ed?.stage === "string" ? ed.stage : status.stage || undefined;
			const hint = typeof ed?.hint === "string" ? ed.hint : undefined;
			const retryable = typeof ed?.retryable === "boolean" ? ed.retryable : undefined;
			throw new BridgeError(code, status.error || `Job ${jobId} failed.`, hint, retryable, stage, ed);
		}
		if (status.status === "cancelled") {
			throw new BridgeError("CANCELLED", `Job ${jobId} was cancelled.`);
		}
		const elapsed = Date.now() - startNow;
		const nextPollMs = fixedPollMs ?? (elapsed < 600 ? 60 : elapsed < 3_000 ? 120 : 250);
		await abortableSleep(nextPollMs, options.signal);
	}
	await cancelRemote();
	const stalled = Date.now() < hardDeadline;
	throw new BridgeError(
		"TIMEOUT",
		stalled
			? `Job ${jobId} stalled with no progress for ${Math.round(stallTimeoutMs / 1000)}s.`
			: `Job ${jobId} exceeded hard limit of ${Math.round(hardCapMs / 60000)} minutes.`,
	);
}
