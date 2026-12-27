@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package vip.mystery0.spw.navidrome.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import vip.mystery0.spw.navidrome.model.Models

internal val palette: NativePalette
    @Composable get() = LocalNativePalette.current

@Composable
internal fun LibraryText(
    text: String,
    modifier: Modifier = Modifier,
    size: Float = 14f,
    color: Color = palette.text,
    weight: FontWeight = FontWeight.Normal,
    lines: Int = 1,
    align: TextAlign = TextAlign.Start,
) {
    BasicText(
        text,
        modifier,
        style =
            TextStyle(
                fontSize = size.sp,
                color = color,
                fontWeight = weight,
                textAlign = align,
                lineHeight = (size * 1.35f).sp,
            ),
        maxLines = lines,
        overflow = TextOverflow.Ellipsis,
    )
}

internal fun Modifier.enterAction(enabled: Boolean = true, action: () -> Unit) = onPreviewKeyEvent {
    if (
        enabled &&
            it.type == KeyEventType.KeyDown &&
            (it.key == Key.Enter || it.key == Key.NumPadEnter)
    ) {
        action()
        true
    } else false
}

@Composable
internal fun LibraryButton(
    label: String,
    icon: LibraryIcon? = null,
    primary: Boolean = false,
    enabled: Boolean = true,
    selected: Boolean? = null,
    grouped: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val active = primary || selected == true
    val fg = if (!enabled) palette.subText else if (active) palette.onHighlight else palette.text
    val bg =
        when {
            !enabled -> palette.disabled
            active -> palette.highlight
            hovered -> palette.hover
            grouped -> Color.Transparent
            else -> palette.input
        }
    Row(
        modifier
            .clip(CircleShape)
            .background(bg)
            .then(
                if (!active && !grouped) Modifier.border(1.dp, palette.cardBorder, CircleShape)
                else Modifier,
            )
            .hoverable(interaction, enabled = enabled)
            .then(
                if (selected != null) Modifier.semantics { this.selected = selected } else Modifier,
            )
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .heightIn(min = 34.dp)
            .padding(horizontal = 12.dp, vertical = 5.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            LibraryGlyph(icon, fg, 15.dp)
            Spacer(Modifier.width(6.dp))
        }
        LibraryText(
            label,
            size = 13f,
            color = fg,
            weight = if (active) FontWeight.SemiBold else FontWeight.Medium,
        )
    }
}

@Composable
internal fun IconButton(
    label: String,
    icon: LibraryIcon,
    enabled: Boolean = true,
    primary: Boolean = false,
    size: Dp = 34.dp,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    var focused by remember { mutableStateOf(false) }
    val bg =
        when {
            !enabled -> Color.Transparent
            primary -> palette.highlight
            hovered || focused -> palette.hover
            else -> Color.Transparent
        }
    Box(
        Modifier.size(size)
            .clip(CircleShape)
            .background(bg)
            .hoverable(interaction)
            .onFocusChanged { focused = it.isFocused }
            .semantics { contentDescription = label }
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        LibraryGlyph(
            icon,
            if (!enabled) palette.subText else if (primary) palette.onHighlight else palette.text,
            if (size < 32.dp) 14.dp else 17.dp,
        )
    }
}

@Composable
internal fun LibraryInput(
    value: String,
    onChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    placeholder: String = label,
    enabled: Boolean = true,
    secret: Boolean = false,
    leading: LibraryIcon? = null,
    onSubmit: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(10.dp)
    BasicTextField(
        value = value,
        onValueChange = onChange,
        modifier =
            modifier
                .onFocusChanged { focused = it.isFocused }
                .then(
                    if (onSubmit != null) Modifier.enterAction(enabled && focused, onSubmit)
                    else Modifier,
                )
                .clip(shape)
                .background(palette.input)
                .border(1.dp, if (focused) palette.highlight else palette.cardBorder, shape)
                .semantics { contentDescription = label },
        enabled = enabled,
        singleLine = true,
        textStyle = TextStyle(color = palette.text, fontSize = 14.sp),
        cursorBrush = SolidColor(palette.highlight),
        visualTransformation =
            if (secret) PasswordVisualTransformation() else VisualTransformation.None,
        decorationBox = { inner ->
            Row(
                Modifier.fillMaxWidth().heightIn(min = 40.dp).padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (leading != null) LibraryGlyph(leading, palette.subText, 16.dp)
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (value.isEmpty())
                        LibraryText(placeholder, size = 13f, color = palette.subText)
                    inner()
                }
                trailing?.invoke()
            }
        },
    )
}

@Composable
internal fun Cover(
    loader: CoverArtLoader,
    id: String,
    pixels: Int,
    modifier: Modifier,
    radius: Dp = 10.dp,
    placeholder: LibraryIcon = LibraryIcon.Disc,
) {
    val image = rememberCoverBitmap(loader, id, pixels)
    BoxWithConstraints(
        modifier.clip(RoundedCornerShape(radius)).background(palette.coverPlaceholder),
        contentAlignment = Alignment.Center,
    ) {
        if (image != null) {
            Image(
                image,
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
        } else {
            LibraryGlyph(placeholder, palette.highlight.copy(alpha = .68f), maxWidth * .43f)
        }
    }
}

@Composable
internal fun CollectionCard(
    s: NativeState,
    item: Models.Collection,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    var focused by remember { mutableStateOf(false) }
    val highlighted = hovered || focused
    val loading = s.quickId == item.id()
    val playLabel = "播放「${item.name()}」"
    Column(
        modifier
            .clip(RoundedCornerShape(12.dp))
            .background(if (highlighted) palette.hover else Color.Transparent)
            .hoverable(interaction)
            .onFocusChanged { focused = it.hasFocus }
            .semantics {
                customActions =
                    listOf(
                        CustomAccessibilityAction(playLabel) {
                            if (!loading) s.quickPlay(item)
                            !loading
                        },
                    )
            }
            .clickable(onClickLabel = "查看详情", role = Role.Button) { s.open(item) }
            .padding(4.dp),
    ) {
        Box(Modifier.fillMaxWidth().aspectRatio(1f)) {
            Cover(s.coverLoader, item.coverId(), 300, Modifier.fillMaxSize())
            if (highlighted || loading) {
                Box(
                    Modifier.fillMaxSize()
                        .clip(RoundedCornerShape(10.dp))
                        .background(palette.scrim),
                )
                Box(Modifier.align(Alignment.BottomEnd).padding(8.dp)) {
                    IconButton(
                        if (loading) "正在准备播放" else playLabel,
                        if (loading) LibraryIcon.Wave else LibraryIcon.Play,
                        primary = true,
                        enabled = !loading,
                        size = 36.dp,
                    ) {
                        s.quickPlay(item)
                    }
                }
            }
        }
        Spacer(Modifier.height(7.dp))
        LibraryText(item.name(), size = 13.5f, weight = FontWeight.SemiBold)
        LibraryText(
            listOf(item.artist(), "${item.count()} 首")
                .filter { it.isNotBlank() }
                .joinToString(" · "),
            size = 12f,
            color = palette.subText,
        )
    }
}

internal fun songTime(ms: Long): String {
    val seconds = ms.coerceAtLeast(0) / 1000
    return "${seconds / 60}:${(seconds % 60).toString().padStart(2,'0')}"
}

@Composable
internal fun SongHeader(wide: Boolean, mixed: Boolean) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LibraryText(
            "#",
            Modifier.width(36.dp),
            size = 12f,
            color = palette.subText,
            align = TextAlign.Center,
        )
        if (mixed) Spacer(Modifier.width(36.dp))
        LibraryText("标题", Modifier.weight(1.4f), size = 12f, color = palette.subText)
        if (wide) {
            LibraryText("艺术家", Modifier.weight(.8f), size = 12f, color = palette.subText)
            if (mixed) LibraryText("专辑", Modifier.weight(.8f), size = 12f, color = palette.subText)
        }
        LibraryText(
            "时长",
            Modifier.width(48.dp),
            size = 12f,
            color = palette.subText,
            align = TextAlign.End,
        )
    }
}

@Composable
internal fun SongRow(s: NativeState, song: Models.Song, index: Int, wide: Boolean, mixed: Boolean) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val focus = remember { FocusRequester() }
    val active = s.playing?.songId() == song.id()
    val playing = active && s.playing?.playing() == true
    val chosen = s.selected == index
    val fg = if (active) palette.highlight else palette.text
    val label = "播放「${song.title()}」"
    Row(
        Modifier.fillMaxWidth()
            .heightIn(min = 50.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(
                if (chosen) palette.selected else if (hovered) palette.hover else Color.Transparent,
            )
            .hoverable(interaction)
            .focusRequester(focus)
            .enterAction(chosen) { s.play(index) }
            .semantics {
                selected = chosen
                if (active) stateDescription = if (playing) "播放中" else "已暂停"
                customActions =
                    listOf(
                        CustomAccessibilityAction(label) {
                            s.play(index)
                            true
                        },
                    )
            }
            .combinedClickable(
                onClickLabel = "选中曲目",
                onClick = {
                    s.selected = index
                    focus.requestFocus()
                },
                onDoubleClick = { s.play(index) },
            )
            .padding(horizontal = 8.dp, vertical = 3.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(36.dp), contentAlignment = Alignment.Center) {
            when {
                hovered ->
                    IconButton(label, LibraryIcon.Play, primary = true, size = 30.dp) {
                        s.play(index)
                    }
                active ->
                    LibraryGlyph(
                        if (playing) LibraryIcon.Wave else LibraryIcon.Pause,
                        if (playing) palette.highlight else palette.subText,
                        17.dp,
                    )
                else -> LibraryText("${index+1}", size = 12f, color = palette.subText)
            }
        }
        if (mixed) Cover(s.coverLoader, song.coverId(), 96, Modifier.size(36.dp), 5.dp)
        Column(Modifier.weight(1.4f)) {
            LibraryText(
                song.title(),
                size = 14f,
                color = fg,
                weight = if (active) FontWeight.SemiBold else FontWeight.Normal,
            )
            if (!wide) {
                val sub =
                    if (mixed)
                        listOf(song.artist(), song.album())
                            .filter { it.isNotBlank() }
                            .joinToString(" · ")
                    else song.artist()
                LibraryText(sub.ifBlank { "未知艺术家" }, size = 12f, color = palette.subText)
            }
        }
        if (wide) {
            LibraryText(
                song.artist().ifBlank { "未知艺术家" },
                Modifier.weight(.8f),
                size = 13f,
                color = palette.subText,
            )
            if (mixed)
                LibraryText(
                    song.album().ifBlank { "未知专辑" },
                    Modifier.weight(.8f),
                    size = 13f,
                    color = palette.subText,
                )
        }
        LibraryText(
            songTime(song.durationMs()),
            Modifier.width(48.dp),
            size = 12f,
            color = palette.subText,
            align = TextAlign.End,
        )
    }
}

@Composable
internal fun Notice(
    message: String,
    warning: Boolean = false,
    error: Boolean = false,
    onClose: () -> Unit,
) {
    val tint =
        when {
            error -> palette.error
            warning -> palette.warning
            else -> palette.subText
        }
    val bg =
        when {
            error -> palette.errorBackground
            warning -> palette.warningBackground
            else -> palette.input
        }
    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(bg)
            .semantics { liveRegion = LiveRegionMode.Polite }
            .padding(start = 12.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        LibraryGlyph(if (error || warning) LibraryIcon.Warning else LibraryIcon.Check, tint, 16.dp)
        LibraryText(message, Modifier.weight(1f), size = 13f, color = tint, lines = 3)
        IconButton("关闭提示", LibraryIcon.Close, onClick = onClose)
    }
}

@Composable
internal fun EmptyLibrary(text: String, icon: LibraryIcon = LibraryIcon.Disc) {
    Column(
        Modifier.fillMaxWidth().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        LibraryGlyph(icon, palette.subText, 28.dp)
        LibraryText(text, color = palette.subText, lines = 3, align = TextAlign.Center)
    }
}
