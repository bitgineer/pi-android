package app.pi.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicSecureTextField
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActionScope
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.KeyboardActionHandler
import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldDecorator
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.pi.i18n.tr
import app.pi.ui.theme.PiMotion
import app.pi.ui.theme.PiShapes
import app.pi.ui.theme.PiSpacing
import app.pi.ui.theme.PiTheme
import kotlinx.coroutines.flow.distinctUntilChanged

private val FIELD_SHAPE = PiShapes.field
private val SEARCH_SHAPE = PiShapes.field

private fun KeyboardActions.toKeyboardActionHandler(imeAction: ImeAction): KeyboardActionHandler? {
    if (this == KeyboardActions.Default) return null
    return KeyboardActionHandler { performDefaultAction ->
        val scope = object : KeyboardActionScope {
            override fun defaultKeyboardAction(imeAction: ImeAction) = performDefaultAction()
        }
        val handler: (KeyboardActionScope.() -> Unit)? = when (imeAction) {
            ImeAction.Done -> onDone
            ImeAction.Go -> onGo
            ImeAction.Next -> onNext
            ImeAction.Previous -> onPrevious
            ImeAction.Search -> onSearch
            ImeAction.Send -> onSend
            else -> onDone ?: onSearch ?: onSend ?: onGo
        }
        if (handler != null) {
            scope.handler()
        } else {
            performDefaultAction()
        }
    }
}

/**
 * Compose 1.13 `TextFieldState`-backed primitive replacing deprecated `BasicTextField(value: String, ...)`.
 *
 * Bridges hoisted `String` state to native [TextFieldState] (and [BasicSecureTextField] for
 * password fields) with zero deprecated API usage, preserving cursor/IME stability.
 */
@Composable
fun PiStateBasicTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    readOnly: Boolean = false,
    textStyle: TextStyle = TextStyle.Default,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    singleLine: Boolean = false,
    maxLines: Int = if (singleLine) 1 else Int.MAX_VALUE,
    minLines: Int = 1,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    onTextLayout: (TextLayoutResult) -> Unit = {},
    interactionSource: MutableInteractionSource? = null,
    cursorBrush: Brush = SolidColor(Color.Black),
    decorationBox: @Composable (innerTextField: @Composable () -> Unit) -> Unit =
        @Composable { innerTextField -> innerTextField() },
) {
    val state = rememberTextFieldState(initialText = value)
    val latestValue by rememberUpdatedState(value)
    val latestOnValueChange by rememberUpdatedState(onValueChange)

    LaunchedEffect(value) {
        if (state.text.toString() != value) {
            state.setTextAndPlaceCursorAtEnd(value)
        }
    }
    LaunchedEffect(state) {
        snapshotFlow { state.text.toString() }
            .distinctUntilChanged()
            .collect { current ->
                if (current != latestValue) {
                    latestOnValueChange(current)
                }
            }
    }

    val lineLimits = if (singleLine) {
        TextFieldLineLimits.SingleLine
    } else {
        TextFieldLineLimits.MultiLine(
            minHeightInLines = minLines.coerceAtLeast(1),
            maxHeightInLines = maxLines.coerceAtLeast(minLines.coerceAtLeast(1)),
        )
    }
    val actionHandler = remember(keyboardActions, keyboardOptions.imeAction) {
        keyboardActions.toKeyboardActionHandler(keyboardOptions.imeAction)
    }
    val decorator = remember(decorationBox) {
        TextFieldDecorator { inner -> decorationBox(inner) }
    }

    if (visualTransformation is PasswordVisualTransformation) {
        BasicSecureTextField(
            state = state,
            modifier = modifier,
            enabled = enabled,
            readOnly = readOnly,
            textStyle = textStyle,
            keyboardOptions = keyboardOptions,
            onKeyboardAction = actionHandler,
            onTextLayout = { getResult -> getResult()?.let(onTextLayout) },
            interactionSource = interactionSource,
            cursorBrush = cursorBrush,
            decorator = decorator,
            textObfuscationMode = TextObfuscationMode.Hidden,
        )
    } else {
        BasicTextField(
            state = state,
            modifier = modifier,
            enabled = enabled,
            readOnly = readOnly,
            textStyle = textStyle,
            keyboardOptions = keyboardOptions,
            onKeyboardAction = actionHandler,
            lineLimits = lineLimits,
            onTextLayout = { getResult -> getResult()?.let(onTextLayout) },
            interactionSource = interactionSource,
            cursorBrush = cursorBrush,
            decorator = decorator,
        )
    }
}

/**
 * Compose 1.13 `TextFieldState`-backed primitive replacing deprecated `BasicTextField(value: TextFieldValue, ...)`.
 */
@Composable
fun PiStateBasicTextField(
    value: TextFieldValue,
    onValueChange: (TextFieldValue) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    readOnly: Boolean = false,
    textStyle: TextStyle = TextStyle.Default,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    singleLine: Boolean = false,
    maxLines: Int = if (singleLine) 1 else Int.MAX_VALUE,
    minLines: Int = 1,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    onTextLayout: (TextLayoutResult) -> Unit = {},
    interactionSource: MutableInteractionSource? = null,
    cursorBrush: Brush = SolidColor(Color.Black),
    decorationBox: @Composable (innerTextField: @Composable () -> Unit) -> Unit =
        @Composable { innerTextField -> innerTextField() },
) {
    val state = rememberTextFieldState(initialText = value.text, initialSelection = value.selection)
    val latestValue by rememberUpdatedState(value)
    val latestOnValueChange by rememberUpdatedState(onValueChange)

    LaunchedEffect(value.text, value.selection) {
        val currentText = state.text.toString()
        val desiredSelection = TextRange(
            value.selection.start.coerceIn(0, value.text.length),
            value.selection.end.coerceIn(0, value.text.length),
        )
        if (currentText != value.text || state.selection != desiredSelection) {
            state.edit {
                if (toString() != value.text) {
                    replace(0, length, value.text)
                }
                selection = desiredSelection
            }
        }
    }
    LaunchedEffect(state) {
        snapshotFlow { state.text.toString() to state.selection }
            .distinctUntilChanged()
            .collect { (text, sel) ->
                val cur = latestValue
                if (text != cur.text || sel != cur.selection) {
                    latestOnValueChange(TextFieldValue(text = text, selection = sel))
                }
            }
    }

    val lineLimits = if (singleLine) {
        TextFieldLineLimits.SingleLine
    } else {
        TextFieldLineLimits.MultiLine(
            minHeightInLines = minLines.coerceAtLeast(1),
            maxHeightInLines = maxLines.coerceAtLeast(minLines.coerceAtLeast(1)),
        )
    }
    val actionHandler = remember(keyboardActions, keyboardOptions.imeAction) {
        keyboardActions.toKeyboardActionHandler(keyboardOptions.imeAction)
    }
    val decorator = remember(decorationBox) {
        TextFieldDecorator { inner -> decorationBox(inner) }
    }

    if (visualTransformation is PasswordVisualTransformation) {
        BasicSecureTextField(
            state = state,
            modifier = modifier,
            enabled = enabled,
            readOnly = readOnly,
            textStyle = textStyle,
            keyboardOptions = keyboardOptions,
            onKeyboardAction = actionHandler,
            onTextLayout = { getResult -> getResult()?.let(onTextLayout) },
            interactionSource = interactionSource,
            cursorBrush = cursorBrush,
            decorator = decorator,
            textObfuscationMode = TextObfuscationMode.Hidden,
        )
    } else {
        BasicTextField(
            state = state,
            modifier = modifier,
            enabled = enabled,
            readOnly = readOnly,
            textStyle = textStyle,
            keyboardOptions = keyboardOptions,
            onKeyboardAction = actionHandler,
            lineLimits = lineLimits,
            onTextLayout = { getResult -> getResult()?.let(onTextLayout) },
            interactionSource = interactionSource,
            cursorBrush = cursorBrush,
            decorator = decorator,
        )
    }
}

/**
 * Unified tactile text field built on [piSurface] & Compose 1.13 [TextFieldState]: subtle
 * specular rim at rest, crisp accent focus ring on focus, and optional label / supporting / error caption.
 */
@Composable
fun PiTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    label: String? = null,
    supporting: String? = null,
    isError: Boolean = false,
    enabled: Boolean = true,
    readOnly: Boolean = false,
    singleLine: Boolean = true,
    maxLines: Int = if (singleLine) 1 else Int.MAX_VALUE,
    minHeight: Dp = 44.dp,
    shape: Shape = FIELD_SHAPE,
    textStyle: TextStyle = PiTheme.text.prose,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val palette = PiTheme.palette
    var focused by remember { mutableStateOf(false) }

    val borderColor by animateColorAsState(
        targetValue = when {
            isError -> palette.error
            focused -> palette.accent
            else -> MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.72f)
        },
        animationSpec = PiMotion.tweenFast(),
        label = "pi-field-border",
    )
    val borderWidth = if (focused || isError) 1.25.dp else PiSpacing.hairlineThin

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (!label.isNullOrBlank()) {
            Text(
                text = label,
                style = PiTheme.text.meta,
                color = if (isError) palette.error else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = minHeight)
                .piSurface(
                    depth = if (focused) PiDepth.Card else PiDepth.Flat,
                    shape = shape,
                    containerColor = containerColor,
                    borderColor = borderColor,
                    borderWidth = borderWidth,
                )
                .then(if (!focused) Modifier.piTrackRecess(shape, isDark = PiTheme.isDark) else Modifier)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = if (singleLine) Alignment.CenterVertically else Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (leading != null) leading()
            Box(
                modifier = Modifier.weight(1f),
                contentAlignment = if (singleLine) Alignment.CenterStart else Alignment.TopStart,
            ) {
                if (value.isEmpty() && placeholder.isNotEmpty()) {
                    Text(
                        text = placeholder,
                        style = textStyle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                        maxLines = if (singleLine) 1 else Int.MAX_VALUE,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                PiStateBasicTextField(
                    value = value,
                    onValueChange = onValueChange,
                    modifier = Modifier
                        .fillMaxWidth()
                        .onFocusChanged { focused = it.isFocused },
                    enabled = enabled,
                    readOnly = readOnly,
                    singleLine = singleLine,
                    maxLines = maxLines,
                    textStyle = textStyle.copy(color = MaterialTheme.colorScheme.onSurface),
                    cursorBrush = SolidColor(palette.accent),
                    keyboardOptions = keyboardOptions,
                    keyboardActions = keyboardActions,
                    visualTransformation = visualTransformation,
                )
            }
            if (trailing != null) trailing()
        }
        if (!supporting.isNullOrBlank()) {
            Text(
                text = supporting,
                style = PiTheme.text.meta,
                color = if (isError) palette.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * Compose 1.13 state-based [PiTextField] backed directly by [TextFieldState] for zero-copy
 * IME composition, native Undo/Redo, and synchronous state edits without recomposition lag.
 */
@Composable
fun PiTextField(
    state: TextFieldState,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    label: String? = null,
    supporting: String? = null,
    isError: Boolean = false,
    enabled: Boolean = true,
    readOnly: Boolean = false,
    lineLimits: TextFieldLineLimits = TextFieldLineLimits.SingleLine,
    minHeight: Dp = 44.dp,
    shape: Shape = FIELD_SHAPE,
    textStyle: TextStyle = PiTheme.text.prose,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    onKeyboardAction: KeyboardActionHandler? = null,
    inputTransformation: InputTransformation? = null,
    outputTransformation: OutputTransformation? = null,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val palette = PiTheme.palette
    var focused by remember { mutableStateOf(false) }
    val singleLine = lineLimits is TextFieldLineLimits.SingleLine

    val borderColor by animateColorAsState(
        targetValue = when {
            isError -> palette.error
            focused -> palette.accent
            else -> MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.72f)
        },
        animationSpec = PiMotion.tweenFast(),
        label = "pi-field-state-border",
    )
    val borderWidth = if (focused || isError) 1.25.dp else PiSpacing.hairlineThin

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (!label.isNullOrBlank()) {
            Text(
                text = label,
                style = PiTheme.text.meta,
                color = if (isError) palette.error else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = minHeight)
                .piSurface(
                    depth = if (focused) PiDepth.Card else PiDepth.Flat,
                    shape = shape,
                    containerColor = containerColor,
                    borderColor = borderColor,
                    borderWidth = borderWidth,
                )
                .then(if (!focused) Modifier.piTrackRecess(shape, isDark = PiTheme.isDark) else Modifier)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = if (singleLine) Alignment.CenterVertically else Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (leading != null) leading()
            Box(
                modifier = Modifier.weight(1f),
                contentAlignment = if (singleLine) Alignment.CenterStart else Alignment.TopStart,
            ) {
                BasicTextField(
                    state = state,
                    modifier = Modifier
                        .fillMaxWidth()
                        .onFocusChanged { focused = it.isFocused },
                    enabled = enabled,
                    readOnly = readOnly,
                    lineLimits = lineLimits,
                    textStyle = textStyle.copy(color = MaterialTheme.colorScheme.onSurface),
                    cursorBrush = SolidColor(palette.accent),
                    keyboardOptions = keyboardOptions,
                    onKeyboardAction = onKeyboardAction,
                    inputTransformation = inputTransformation,
                    outputTransformation = outputTransformation,
                    decorator = TextFieldDecorator { innerTextField ->
                        Box(contentAlignment = if (singleLine) Alignment.CenterStart else Alignment.TopStart) {
                            if (state.text.isEmpty() && placeholder.isNotEmpty()) {
                                Text(
                                    text = placeholder,
                                    style = textStyle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                                    maxLines = if (singleLine) 1 else Int.MAX_VALUE,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            innerTextField()
                        }
                    },
                )
            }
            if (trailing != null) trailing()
        }
        if (!supporting.isNullOrBlank()) {
            Text(
                text = supporting,
                style = PiTheme.text.meta,
                color = if (isError) palette.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * Unified tactile search field with leading magnifying glass and one-tap clear button.
 */
@Composable
fun PiSearchField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    minHeight: Dp = 40.dp,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerLow,
) {
    PiTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier,
        placeholder = placeholder,
        singleLine = true,
        minHeight = minHeight,
        shape = SEARCH_SHAPE,
        containerColor = containerColor,
        leading = {
            Icon(
                imageVector = PiIcons.Search,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        },
        trailing = if (value.isNotEmpty()) {
            {
                Box(
                    modifier = Modifier
                        .size(24.dp)
                        .clip(CircleShape)
                        .piClickable(
                            pressedScale = PiMotion.pressScaleStrong,
                            haptic = PiHaptic.Tick,
                            onClick = { onValueChange("") },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = PiIcons.Close,
                        contentDescription = tr("清空搜索", "Clear search"),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        } else {
            null
        },
    )
}

/**
 * Compose 1.13 state-based search field backed by [TextFieldState].
 */
@Composable
fun PiSearchField(
    state: TextFieldState,
    placeholder: String,
    modifier: Modifier = Modifier,
    minHeight: Dp = 40.dp,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    onKeyboardAction: KeyboardActionHandler? = null,
) {
    PiTextField(
        state = state,
        modifier = modifier,
        placeholder = placeholder,
        lineLimits = TextFieldLineLimits.SingleLine,
        minHeight = minHeight,
        shape = SEARCH_SHAPE,
        containerColor = containerColor,
        onKeyboardAction = onKeyboardAction,
        leading = {
            Icon(
                imageVector = PiIcons.Search,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        },
        trailing = if (state.text.isNotEmpty()) {
            {
                Box(
                    modifier = Modifier
                        .size(24.dp)
                        .clip(CircleShape)
                        .piClickable(
                            pressedScale = PiMotion.pressScaleStrong,
                            haptic = PiHaptic.Tick,
                            onClick = { state.clearText() },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = PiIcons.Close,
                        contentDescription = tr("清空搜索", "Clear search"),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        } else {
            null
        },
    )
}
