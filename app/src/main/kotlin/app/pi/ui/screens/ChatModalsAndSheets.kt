package app.pi.ui.screens

import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.pi.i18n.tr
import app.pi.protocol.PiImage
import app.pi.ui.PiSessionViewModel
import app.pi.ui.blocks.PiImageViewer
import app.pi.ui.components.PiDepth
import app.pi.ui.components.PiHaptic
import app.pi.ui.components.PiSheet
import app.pi.ui.components.PiType
import app.pi.ui.components.piInteractiveSurface
import app.pi.ui.extension.ExtensionHubShortcut
import app.pi.ui.extension.ExtensionWidgetSurfaceSheet
import app.pi.ui.extension.ExtensionWidgetsSheet
import app.pi.ui.theme.PiShapes
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme

internal sealed interface ViewedGallery {
    data class Static(val images: List<PiImage>, val initialIndex: Int = 0) : ViewedGallery
    data class Staged(val initialIndex: Int = 0) : ViewedGallery
}

internal class LiveScrollAnchor(
    var key: String? = null,
    var fallbackKey: String? = null,
    var offset: Int = 0,
) {
    fun set(key: String?, fallbackKey: String?, offset: Int) {
        this.key = key
        this.fallbackKey = fallbackKey
        this.offset = offset
    }

    fun clear() {
        key = null
        fallbackKey = null
        offset = 0
    }
}

/**
 * Modal sheets, extension widget inspectors, prompt history picker, and full-screen image
 * gallery extracted from [ChatScreen] so the conversation body stays focused on layout & scroll.
 */
@Composable
internal fun ChatModalsAndSheets(
    state: PiSessionViewModel.UiState,
    session: PiSessionViewModel,
    sheet: ChatSheet?,
    onSheet: (ChatSheet?) -> Unit,
    attachmentSheetOpen: Boolean,
    onDismissAttachmentSheet: () -> Unit,
    clipboardImageUri: () -> Uri?,
    attachments: List<PiImage>,
    onUpdateAttachments: (List<PiImage>) -> Unit,
    onPickPhotos: () -> Unit,
    onPickFiles: () -> Unit,
    onPasteClipboardImage: (Uri) -> Unit,
    onInsertMention: () -> Unit,
    promptHistoryOpen: Boolean,
    recentPrompts: List<String>,
    onPickPromptHistory: (String) -> Unit,
    onDismissPromptHistory: () -> Unit,
    widgetsInspectorOpen: Boolean,
    onDismissWidgetsInspector: () -> Unit,
    hiddenWidgetKeys: List<String>,
    hiddenWidgetSet: Set<String>,
    onToggleHideWidget: (String) -> Unit,
    interactingWidgetKey: String?,
    onInteractingWidgetKey: (String?) -> Unit,
    viewedGallery: ViewedGallery?,
    onDismissGallery: () -> Unit,
) {
    ChatSheetHost(sheet = sheet, onSheet = onSheet, state = state, session = session)

    if (attachmentSheetOpen) {
        val clipImg = clipboardImageUri()
        AttachmentPickerSheet(
            hasClipboardImage = clipImg != null,
            stagedCount = attachments.size,
            maxPerMessage = state.meta.model?.inputLimits?.images?.maxPerMessage,
            onPickPhotos = onPickPhotos,
            onPickFiles = onPickFiles,
            onPasteClipboardImage = {
                val uri = clipboardImageUri()
                if (uri != null) {
                    onPasteClipboardImage(uri)
                } else {
                    session.notifyUser(tr("剪贴板里当前没有可读取的图片。", "No readable image found in clipboard."), warning = true)
                }
            },
            onInsertMention = onInsertMention,
            onDismiss = onDismissAttachmentSheet,
        )
    }

    if (promptHistoryOpen && recentPrompts.isNotEmpty()) {
        PromptHistorySheet(
            prompts = recentPrompts,
            onPick = onPickPromptHistory,
            onDismiss = onDismissPromptHistory,
        )
    }

    if (widgetsInspectorOpen) {
        val hubShortcuts = remember(state.extensionShortcuts) {
            state.extensionShortcuts.mapNotNull { sc ->
                val key = sc.shortcut.trim()
                if (key.isEmpty()) return@mapNotNull null
                ExtensionHubShortcut(
                    key = key,
                    label = key,
                    description = sc.description?.takeIf { it.isNotBlank() },
                )
            }
        }
        ExtensionWidgetsSheet(
            header = state.ext.header,
            footer = state.ext.footer,
            statuses = state.ext.statuses,
            widgets = state.ext.widgets,
            editorTakeover = state.ext.editorTakeover,
            onOpenCustomEditor = {
                onDismissWidgetsInspector()
                session.openCustomEditor()
            },
            onInteract = { panel -> onInteractingWidgetKey(panel.key) },
            onDismiss = onDismissWidgetsInspector,
            shortcuts = hubShortcuts,
            hiddenWidgetKeys = hiddenWidgetSet,
            onToggleHideWidget = onToggleHideWidget,
            onTriggerShortcut = session::triggerExtensionShortcut,
        )
    }

    interactingWidgetKey?.let { activeKey ->
        val activePanel = (listOfNotNull(state.ext.header, state.ext.footer) + state.ext.widgets)
            .firstOrNull { it.key == activeKey && it.surfaceId != null }
        if (activePanel == null) {
            onInteractingWidgetKey(null)
        } else {
            ExtensionWidgetSurfaceSheet(
                panel = activePanel,
                onInput = session::sendSurfaceInput,
                onMouse = session::sendSurfaceMouse,
                onResize = session::resizeSurface,
                onResetResize = session::resetSurfaceSize,
                onDismiss = { onInteractingWidgetKey(null) },
            )
        }
    }

    viewedGallery?.let { gallery ->
        when (gallery) {
            is ViewedGallery.Static -> {
                if (gallery.images.isNotEmpty()) {
                    PiImageViewer(
                        images = gallery.images,
                        initialIndex = gallery.initialIndex.coerceIn(0, gallery.images.lastIndex),
                        onDismiss = onDismissGallery,
                        onMessage = { session.notifyUser(it) },
                    )
                } else {
                    onDismissGallery()
                }
            }
            is ViewedGallery.Staged -> {
                if (attachments.isNotEmpty()) {
                    PiImageViewer(
                        images = attachments,
                        initialIndex = gallery.initialIndex.coerceIn(0, attachments.lastIndex),
                        onDismiss = onDismissGallery,
                        onMessage = { session.notifyUser(it) },
                        onRemoveAt = { removeIdx ->
                            val next = attachments.filterIndexed { i, _ -> i != removeIdx }
                            onUpdateAttachments(next)
                            if (next.isEmpty()) onDismissGallery()
                        },
                    )
                } else {
                    onDismissGallery()
                }
            }
        }
    }
}

@Composable
internal fun PromptHistorySheet(
    prompts: List<String>,
    onPick: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val palette = PiTheme.palette
    PiSheet(onDismiss = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = PiSpacing.pageHorizontal)
                .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = tr("历史消息", "Prompt History"),
                    modifier = Modifier.weight(1f),
                    style = PiType.title,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = tr("最近 ${prompts.size} 条", "Last ${prompts.size}"),
                    style = PiTheme.text.meta,
                    color = palette.muted,
                )
            }
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 380.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                itemsIndexed(prompts, key = { idx, text -> "$idx:$text" }, contentType = { _, _ -> "history_prompt" }) { _, text ->
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .piInteractiveSurface(
                                depth = PiDepth.Flat,
                                shape = PiShapes.card,
                                containerColor = MaterialTheme.colorScheme.surfaceContainer,
                                borderColor = palette.borderMuted.copy(alpha = 0.5f),
                                borderWidth = PiSpacing.hairlineThin,
                                onClickLabel = tr("填入输入框", "Fill composer"),
                                haptic = PiHaptic.Tick,
                            ) { onPick(text) }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        Text(
                            text = text,
                            style = PiTheme.text.prose,
                            color = palette.text,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}
