package kuroha.novel.addon

import android.graphics.Typeface
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.koitharu.kotatsu.novel.addon.NovelHostBridge
import org.koitharu.kotatsu.novel.addon.NovelReaderCallbacks
import org.koitharu.kotatsu.novel.addon.NovelReaderState
import java.io.File

private enum class ReaderThemePreset(
    val label: String,
    val bg: Color?,
    val fg: Color?,
) {
    SYSTEM("System", null, null),
    PAPER("Paper", Color(0xFFFAF8F5), Color(0xFF1F1C18)),
    SEPIA("Sepia", Color(0xFFF4ECD8), Color(0xFF3E2F1C)),
    DARK("Dark", Color(0xFF16181D), Color(0xFFDCE0E8)),
    OLED("OLED", Color(0xFF000000), Color(0xFFD5D5D5)),
}

private data class ReaderSettings(
    val fontSizeSp: Float = 18f,
    val lineHeightMult: Float = 1.6f,
    val paragraphSpacingDp: Float = 12f,
    val sideMarginDp: Float = 20f,
    val fontFamilyKey: String = "serif",
    val customFontPath: String? = null,
    val justify: Boolean = false,
    val bionicReading: Boolean = false,
    val themeName: String = ReaderThemePreset.SYSTEM.name,
) {
    fun save(file: File) {
        runCatching {
            file.parentFile?.mkdirs()
            val obj = JSONObject().apply {
                put("fontSizeSp", fontSizeSp.toDouble())
                put("lineHeightMult", lineHeightMult.toDouble())
                put("paragraphSpacingDp", paragraphSpacingDp.toDouble())
                put("sideMarginDp", sideMarginDp.toDouble())
                put("fontFamilyKey", fontFamilyKey)
                put("customFontPath", customFontPath ?: "")
                put("justify", justify)
                put("bionicReading", bionicReading)
                put("themeName", themeName)
            }
            file.writeText(obj.toString())
        }
    }

    companion object {
        fun load(file: File): ReaderSettings {
            if (!file.exists()) return ReaderSettings()
            return runCatching {
                val obj = JSONObject(file.readText())
                ReaderSettings(
                    fontSizeSp = obj.optDouble("fontSizeSp", 18.0).toFloat().coerceIn(12f, 34f),
                    lineHeightMult = obj.optDouble("lineHeightMult", 1.6).toFloat().coerceIn(1.2f, 2.2f),
                    paragraphSpacingDp = obj.optDouble("paragraphSpacingDp", 12.0).toFloat().coerceIn(4f, 28f),
                    sideMarginDp = obj.optDouble("sideMarginDp", 20.0).toFloat().coerceIn(8f, 48f),
                    fontFamilyKey = obj.optString("fontFamilyKey", "serif"),
                    customFontPath = obj.optString("customFontPath").takeIf { it.isNotBlank() && File(it).exists() },
                    justify = obj.optBoolean("justify", false),
                    bionicReading = obj.optBoolean("bionicReading", false),
                    themeName = obj.optString("themeName", ReaderThemePreset.SYSTEM.name),
                )
            }.getOrDefault(ReaderSettings())
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun KurohaNovelReaderScreen(
    host: NovelHostBridge,
    state: NovelReaderState,
    callbacks: NovelReaderCallbacks,
) {
    val prefsFile = remember { File(host.addonDataDir, "reader_prefs.json") }
    var settings by remember { mutableStateOf(ReaderSettings.load(prefsFile)) }
    var showChrome by remember { mutableStateOf(true) }
    var showAppearanceSheet by remember { mutableStateOf(false) }
    var showTocSheet by remember { mutableStateOf(false) }
    var showSearchBar by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var activeMatchIdx by remember { mutableIntStateOf(0) }

    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()

    fun updateSettings(transform: (ReaderSettings) -> ReaderSettings) {
        val next = transform(settings)
        settings = next
        next.save(prefsFile)
    }

    val themePreset = remember(settings.themeName) {
        ReaderThemePreset.entries.firstOrNull { it.name == settings.themeName } ?: ReaderThemePreset.SYSTEM
    }
    val bgColor = themePreset.bg ?: MaterialTheme.colorScheme.background
    val fgColor = themePreset.fg ?: MaterialTheme.colorScheme.onBackground
    val secondaryFg = fgColor.copy(alpha = 0.68f)

    val fontFamily = remember(settings.fontFamilyKey, settings.customFontPath) {
        val custom = settings.customFontPath
        if (settings.fontFamilyKey == "custom" && !custom.isNullOrBlank() && File(custom).exists()) {
            runCatching { FontFamily(Typeface.createFromFile(custom)) }.getOrDefault(FontFamily.Serif)
        } else {
            when (settings.fontFamilyKey) {
                "sans" -> FontFamily.SansSerif
                "mono" -> FontFamily.Monospace
                else -> FontFamily.Serif
            }
        }
    }

    val blocks = remember(state.htmlContent, settings.bionicReading, searchQuery) {
        state.htmlContent?.let {
            NovelHtmlParser.parse(
                html = it,
                bionicReading = settings.bionicReading,
                searchQuery = if (showSearchBar) searchQuery else "",
            )
        }.orEmpty()
    }

    val matchingBlockIndices = remember(blocks, searchQuery, showSearchBar) {
        val q = searchQuery.trim()
        if (!showSearchBar || q.isEmpty()) emptyList()
        else blocks.mapIndexedNotNull { idx, b ->
            if (b.plainText.contains(q, ignoreCase = true)) idx else null
        }
    }

    // Restore character-offset position when chapter loads
    LaunchedEffect(state.chapterIndex, blocks.size) {
        if (blocks.isNotEmpty()) {
            val targetOffset = state.initialCharOffset
            val idx = if (targetOffset <= 0) {
                0
            } else {
                blocks.indexOfFirst { it.endCharOffset >= targetOffset }.coerceAtLeast(0)
            }
            listState.scrollToItem(idx)
        }
    }

    // Report character-offset progress as user scrolls
    LaunchedEffect(listState, blocks, state.chapterIndex) {
        snapshotFlow { listState.firstVisibleItemIndex }
            .distinctUntilChanged()
            .collect { firstIdx ->
                if (blocks.isNotEmpty() && firstIdx in blocks.indices) {
                    val charOffset = blocks[firstIdx].startCharOffset
                    val frac = if (blocks.size <= 1) 1f else (firstIdx.toFloat() / (blocks.size - 1).toFloat()).coerceIn(0f, 1f)
                    callbacks.onCharOffsetChanged(state.chapterIndex, charOffset, frac)
                }
            }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(bgColor)
            .pointerInput(Unit) {
                detectTransformGestures { _, _, zoom, _ ->
                    if (zoom != 1f) {
                        val delta = (zoom - 1f) * 8f
                        updateSettings { s ->
                            s.copy(fontSizeSp = (s.fontSizeSp + delta).coerceIn(12f, 34f))
                        }
                    }
                }
            }
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = { showChrome = !showChrome },
                )
            },
    ) {
        when {
            state.isLoading -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }
            state.errorMessage != null -> {
                Box(modifier = Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            text = state.errorMessage ?: "Error loading chapter",
                            color = fgColor,
                            textAlign = TextAlign.Center,
                        )
                        Button(onClick = callbacks::onRetry) { Text("Retry") }
                    }
                }
            }
            else -> {
                val textAlign = if (settings.justify) TextAlign.Justify else TextAlign.Start
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = settings.sideMarginDp.dp,
                        end = settings.sideMarginDp.dp,
                        top = 84.dp,
                        bottom = 112.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(settings.paragraphSpacingDp.dp),
                ) {
                    item(key = "chapter_header") {
                        Column(modifier = Modifier.padding(bottom = 12.dp)) {
                            Text(
                                text = state.chapterTitle,
                                fontSize = (settings.fontSizeSp * 1.35f).sp,
                                lineHeight = (settings.fontSizeSp * 1.6f).sp,
                                fontWeight = FontWeight.Bold,
                                fontFamily = fontFamily,
                                color = fgColor,
                            )
                            Spacer(Modifier.height(6.dp))
                            HorizontalDivider(color = fgColor.copy(alpha = 0.16f))
                        }
                    }

                    itemsIndexed(blocks) { _, block ->
                        when (block) {
                            is NovelBlock.Heading -> {
                                val mult = when (block.level) {
                                    1 -> 1.35f
                                    2 -> 1.22f
                                    else -> 1.12f
                                }
                                Text(
                                    text = block.text,
                                    fontSize = (settings.fontSizeSp * mult).sp,
                                    lineHeight = (settings.fontSizeSp * mult * 1.3f).sp,
                                    fontWeight = FontWeight.SemiBold,
                                    fontFamily = fontFamily,
                                    color = fgColor,
                                    modifier = Modifier.padding(top = 8.dp),
                                )
                            }
                            is NovelBlock.Paragraph -> {
                                Text(
                                    text = block.text,
                                    fontSize = settings.fontSizeSp.sp,
                                    lineHeight = (settings.fontSizeSp * settings.lineHeightMult).sp,
                                    fontFamily = fontFamily,
                                    color = fgColor,
                                    textAlign = textAlign,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                            is NovelBlock.BlockQuote -> {
                                val barColor = fgColor.copy(alpha = 0.35f)
                                Text(
                                    text = block.text,
                                    fontSize = (settings.fontSizeSp * 0.96f).sp,
                                    lineHeight = (settings.fontSizeSp * settings.lineHeightMult).sp,
                                    fontFamily = fontFamily,
                                    fontStyle = FontStyle.Italic,
                                    color = secondaryFg,
                                    textAlign = textAlign,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .drawBehind {
                                            drawLine(
                                                color = barColor,
                                                start = Offset(0f, 0f),
                                                end = Offset(0f, size.height),
                                                strokeWidth = 3.dp.toPx(),
                                            )
                                        }
                                        .padding(start = 14.dp, top = 4.dp, bottom = 4.dp),
                                )
                            }
                            is NovelBlock.SceneBreak -> {
                                Box(
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = "•  •  •",
                                        color = secondaryFg,
                                        fontSize = 14.sp,
                                    )
                                }
                            }
                        }
                    }

                    item(key = "chapter_footer") {
                        Spacer(Modifier.height(24.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            OutlinedButton(
                                onClick = { callbacks.onSelectChapter(state.chapterIndex - 1) },
                                enabled = state.chapterIndex > 0,
                            ) { Text("Previous") }
                            Button(
                                onClick = { callbacks.onSelectChapter(state.chapterIndex + 1) },
                                enabled = state.chapterIndex < state.chapters.lastIndex,
                            ) { Text("Next Chapter") }
                        }
                    }
                }
            }
        }

        // Top Chrome Bar + Live In-Chapter Search
        AnimatedVisibility(
            visible = showChrome || showSearchBar,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.TopCenter),
        ) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.96f),
                tonalElevation = 3.dp,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.statusBarsPadding().padding(horizontal = 12.dp, vertical = 8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextButton(onClick = callbacks::onBack) { Text("Back") }
                        Column(modifier = Modifier.weight(1f).padding(horizontal = 6.dp)) {
                            Text(
                                text = state.bookTitle,
                                style = MaterialTheme.typography.titleSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = state.chapterTitle,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        TextButton(onClick = { showSearchBar = !showSearchBar }) { Text("Find") }
                        TextButton(onClick = { showTocSheet = true }) { Text("ToC") }
                        TextButton(onClick = { showAppearanceSheet = true }) { Text("Aa") }
                    }

                    if (showSearchBar) {
                        Spacer(Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            OutlinedTextField(
                                value = searchQuery,
                                onValueChange = {
                                    searchQuery = it
                                    activeMatchIdx = 0
                                },
                                placeholder = { Text("Search in chapter…") },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = if (matchingBlockIndices.isEmpty()) "0" else "${activeMatchIdx + 1}/${matchingBlockIndices.size}",
                                style = MaterialTheme.typography.labelMedium,
                            )
                            TextButton(
                                enabled = matchingBlockIndices.isNotEmpty(),
                                onClick = {
                                    val next = (activeMatchIdx - 1 + matchingBlockIndices.size) % matchingBlockIndices.size
                                    activeMatchIdx = next
                                    scope.launch { listState.animateScrollToItem(matchingBlockIndices[next] + 1) }
                                },
                            ) { Text("Prev") }
                            TextButton(
                                enabled = matchingBlockIndices.isNotEmpty(),
                                onClick = {
                                    val next = (activeMatchIdx + 1) % matchingBlockIndices.size
                                    activeMatchIdx = next
                                    scope.launch { listState.animateScrollToItem(matchingBlockIndices[next] + 1) }
                                },
                            ) { Text("Next") }
                        }
                    }
                }
            }
        }

        // Bottom Chrome Bar (Progress Slider + Prev/Next)
        AnimatedVisibility(
            visible = showChrome && blocks.isNotEmpty(),
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.96f),
                tonalElevation = 3.dp,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.navigationBarsPadding().padding(horizontal = 16.dp, vertical = 10.dp)) {
                    val maxIdx = (blocks.size - 1).coerceAtLeast(1)
                    val curIdx = listState.firstVisibleItemIndex.coerceIn(0, maxIdx)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "Ch. ${state.chapterIndex + 1} / ${state.chapters.size.coerceAtLeast(1)}",
                            style = MaterialTheme.typography.labelMedium,
                        )
                        Text(
                            text = "${((curIdx.toFloat() / maxIdx.toFloat()) * 100).toInt()}%",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Slider(
                        value = curIdx.toFloat(),
                        onValueChange = { v ->
                            scope.launch { listState.scrollToItem(v.toInt().coerceIn(0, maxIdx)) }
                        },
                        valueRange = 0f..maxIdx.toFloat(),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        TextButton(
                            onClick = { callbacks.onSelectChapter(state.chapterIndex - 1) },
                            enabled = state.chapterIndex > 0,
                        ) { Text("← Prev") }
                        TextButton(
                            onClick = { callbacks.onSelectChapter(state.chapterIndex + 1) },
                            enabled = state.chapterIndex < state.chapters.lastIndex,
                        ) { Text("Next →") }
                    }
                }
            }
        }
    }

    // Appearance Bottom Sheet
    if (showAppearanceSheet) {
        ModalBottomSheet(onDismissRequest = { showAppearanceSheet = false }) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp).navigationBarsPadding(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("Reading Appearance", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)

                // Theme presets
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    ReaderThemePreset.entries.forEach { preset ->
                        FilterChip(
                            selected = settings.themeName == preset.name,
                            onClick = { updateSettings { it.copy(themeName = preset.name) } },
                            label = { Text(preset.label) },
                        )
                    }
                }

                // Font family + Custom TTF/OTF
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    listOf("serif" to "Serif", "sans" to "Sans", "mono" to "Mono").forEach { (key, label) ->
                        FilterChip(
                            selected = settings.fontFamilyKey == key,
                            onClick = { updateSettings { it.copy(fontFamilyKey = key) } },
                            label = { Text(label) },
                        )
                    }
                    FilledTonalButton(
                        onClick = {
                            callbacks.onPickCustomFont { path ->
                                if (!path.isNullOrBlank()) {
                                    updateSettings { it.copy(fontFamilyKey = "custom", customFontPath = path) }
                                }
                            }
                        },
                    ) { Text(if (settings.customFontPath != null) "Custom ✓" else "TTF/OTF") }
                }

                LabeledSlider(
                    label = "Font Size (${settings.fontSizeSp.toInt()} sp)",
                    value = settings.fontSizeSp,
                    range = 12f..34f,
                    onChange = { v -> updateSettings { it.copy(fontSizeSp = v) } },
                )
                LabeledSlider(
                    label = "Line Height (${String.format("%.1f", settings.lineHeightMult)}x)",
                    value = settings.lineHeightMult,
                    range = 1.2f..2.2f,
                    onChange = { v -> updateSettings { it.copy(lineHeightMult = v) } },
                )
                LabeledSlider(
                    label = "Paragraph Spacing (${settings.paragraphSpacingDp.toInt()} dp)",
                    value = settings.paragraphSpacingDp,
                    range = 4f..28f,
                    onChange = { v -> updateSettings { it.copy(paragraphSpacingDp = v) } },
                )
                LabeledSlider(
                    label = "Margins (${settings.sideMarginDp.toInt()} dp)",
                    value = settings.sideMarginDp,
                    range = 8f..48f,
                    onChange = { v -> updateSettings { it.copy(sideMarginDp = v) } },
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("Justify Text")
                    Switch(
                        checked = settings.justify,
                        onCheckedChange = { checked -> updateSettings { it.copy(justify = checked) } },
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("Bionic Reading")
                    Switch(
                        checked = settings.bionicReading,
                        onCheckedChange = { checked -> updateSettings { it.copy(bionicReading = checked) } },
                    )
                }
                Spacer(Modifier.height(12.dp))
            }
        }
    }

    // Indented Table of Contents Sheet
    if (showTocSheet) {
        ModalBottomSheet(onDismissRequest = { showTocSheet = false }) {
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).navigationBarsPadding()) {
                Text(
                    text = "Table of Contents (${state.chapters.size})",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().height(420.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    itemsIndexed(state.chapters) { idx, ch ->
                        val isCurrent = idx == state.chapterIndex
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = if (isCurrent) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    showTocSheet = false
                                    callbacks.onSelectChapter(idx)
                                },
                        ) {
                            Text(
                                text = ch.name,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Normal,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(
                                    start = (12 + ch.depth.coerceAtMost(4) * 16).dp,
                                    end = 12.dp,
                                    top = 10.dp,
                                    bottom = 10.dp,
                                ),
                            )
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
            }
        }
    }
}

@Composable
private fun LabeledSlider(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onChange: (Float) -> Unit,
) {
    Column {
        Text(label, style = MaterialTheme.typography.labelMedium)
        Slider(value = value, onValueChange = onChange, valueRange = range)
    }
}
