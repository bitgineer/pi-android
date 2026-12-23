package app.pi.ui

import android.content.ComponentCallbacks2
import app.pi.PiApplication
import app.pi.bridge.DeviceShizuku
import app.pi.bridge.HeadlessBrowserEngine
import app.pi.bridge.PiAnimatedImages
import app.pi.bridge.PiGuestImageTransformer
import app.pi.bridge.media.MediaExecutionScheduler
import app.pi.bridge.studio.PiStudioEngine
import app.pi.ui.blocks.ParseCaches
import app.pi.ui.blocks.PiImageCache
import app.pi.ui.render.PiRichBlockHeightCache
import app.pi.ui.render.RowHeightCache
import app.pi.ui.render.clearPiCodeHighlightCache
import app.pi.ui.render.clearPiMarkdownDocCache
import app.pi.ui.render.rich.PiTreeParseCache
import app.pi.ui.render.rich.svg.PiMathDrawCache
import app.pi.ui.render.rich.svg.PiMathRenderEngine
import app.pi.ui.render.rich.svg.PiMermaidRenderEngine
import app.pi.ui.render.rich.svg.clearPiMermaidDrawCache
import app.pi.ui.render.rich.svg.clearPiSvgDrawCache

/**
 * 进程级统一内存裁剪器：接入 `MainActivity.onTrimMemory` 与会话切换。
 *
 * 旧架构里 `PiImageCache.clear()` / `ParseCaches.clear()` 没有任何调用方，
 * 后台驻留时 ~76+ MiB 的位图和文本解析缓存一直占着堆内存，极易在切换应用后被 Android LMK 杀进程连带干掉 Node 引擎。
 */
internal object PiMemoryTrimmer {

    /** 切换或新建会话时释放旧会话的文本解析、行高与代码高亮缓存（位图缓存靠自身 32 MiB LRU 保留）。 */
    fun onSessionReplaced() {
        ParseCaches.clear()
        PiTreeParseCache.clear()
        clearPiMarkdownDocCache()
        clearPiCodeHighlightCache()
        RowHeightCache.shared.clear()
        PiRichBlockHeightCache.clear()
        MediaExecutionScheduler.clearCaches(aggressive = false)
    }

    /**
     * 响应系统 `ComponentCallbacks2.onTrimMemory(level)` 分级释放：
     *  - 进入后台（UI 不可见）：先释动图原始字节、文本解析缓存、高亮/Mermaid 缓存，并裁剪空闲无头浏览器；
     *  - 内存告警或深度后台：连带释放全部解码位图、关闭无头浏览器会话、解绑 Shizuku UserService，把堆压到最低以保活引擎进程。
     */
    @Suppress("DEPRECATION")
    fun onTrimMemory(level: Int) {
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            PiAnimatedImages.clear()
            ParseCaches.clear()
            PiTreeParseCache.clear()
            clearPiMarkdownDocCache()
            clearPiCodeHighlightCache()
            MediaExecutionScheduler.clearCaches(aggressive = false)
            runCatching { HeadlessBrowserEngine.trimMemory(aggressive = false) }
            runCatching { PiStudioEngine.trimMemory(PiApplication.context, aggressive = false) }
        }
        if (
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
        ) {
            PiImageCache.clear()
            PiGuestImageTransformer.clearBitmapCache()
            clearPiMermaidDrawCache()
            clearPiSvgDrawCache()
            PiMermaidRenderEngine.clearCaches()
            PiMathRenderEngine.clearCaches()
            PiMathDrawCache.clear()
            RowHeightCache.shared.clear()
            PiRichBlockHeightCache.clear()
            MediaExecutionScheduler.clearCaches(aggressive = true)
            app.pi.update.AppUpdater.clearCache()
            runCatching { HeadlessBrowserEngine.trimMemory(aggressive = true) }
            runCatching { PiStudioEngine.trimMemory(PiApplication.context, aggressive = true) }
            runCatching { DeviceShizuku.unbindIfBound(PiApplication.context) }
        }
    }

}
