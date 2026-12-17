package app.pi.bridge

/**
 * The four native device capability groups in「设置 → 设备能力」.
 *
 * Every group is an explicit user opt-in (`defaultEnabled = false`), so when all
 * groups are off, the Pi bridge extension injects zero device tools and consumes
 * strictly 0 prompt tokens.
 */
enum class DeviceCapability(
    val id: String,
    val title: String,
    val summary: String,
    val defaultEnabled: Boolean,
) {
    MediaLibrary(
        id = "media_library",
        title = "相册与素材库",
        summary = "MediaStore 筛选检索相册、轨道探测、EXIF 编辑、抽帧/接触表/时间轴条、分镜/异常扫描、BS.1770-5 音频分析与写入相册",
        defaultEnabled = false,
    ),

    VideoEngine(
        id = "video_engine",
        title = "硬件视频引擎（Studio）",
        summary = "Media3 1.11 四级零拷贝硬件引擎：智能无损直通、单遍 GPU 调色/转场、RenderNode 字幕、Lottie 与 HyperFrames 合成",
        defaultEnabled = false,
    ),

    GpuRenderer(
        id = "gpu_renderer",
        title = "内置浏览器与网页引擎",
        summary = "支持无头后台与有头接管的双态 Chromium 浏览器（Cookie/抓包/长截图/PDF/自动休眠）",
        defaultEnabled = false,
    ),

    ShizukuShell(
        id = "shizuku_shell",
        title = "Shizuku 设备 Shell",
        summary = "通过 Shizuku 官方 UserService（兼容 Sui）以 ADB（uid=2000）或 Root 身份执行系统命令",
        defaultEnabled = false,
    ),

    ;

    companion object {
        fun fromId(id: String?): DeviceCapability? =
            if (id == null) null else entries.firstOrNull { it.id == id }
    }
}

/**
 * Live state of a capability group, shown in Settings and reported by `/app/health`.
 */
data class DeviceCapabilityState(
    val capability: DeviceCapability,
    val enabled: Boolean,
    val enabledForSession: Boolean,
    val usable: Boolean,
    val reason: String?,
)
