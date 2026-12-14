package kuroha.novel.addon

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode

internal sealed interface NovelBlock {
    val startCharOffset: Int
    val endCharOffset: Int
    val plainText: String

    data class Heading(
        val level: Int,
        val text: AnnotatedString,
        override val startCharOffset: Int,
        override val endCharOffset: Int,
        override val plainText: String,
    ) : NovelBlock

    data class Paragraph(
        val text: AnnotatedString,
        override val startCharOffset: Int,
        override val endCharOffset: Int,
        override val plainText: String,
    ) : NovelBlock

    data class BlockQuote(
        val text: AnnotatedString,
        override val startCharOffset: Int,
        override val endCharOffset: Int,
        override val plainText: String,
    ) : NovelBlock

    data class SceneBreak(
        override val startCharOffset: Int,
        override val endCharOffset: Int,
    ) : NovelBlock {
        override val plainText: String = ""
    }
}

internal object NovelHtmlParser {

    fun parse(
        html: String,
        bionicReading: Boolean,
        searchQuery: String = "",
        highlightBg: Color = Color(0x66FFD54F),
    ): List<NovelBlock> {
        val doc = Jsoup.parse(html)
        doc.select("script, style, noscript, nav, iframe").remove()
        val body = doc.body() ?: return emptyList()

        val rawBlocks = mutableListOf<RawBlock>()
        collectBlocks(body, rawBlocks)

        if (rawBlocks.isEmpty()) {
            val fallback = body.text().trim()
            if (fallback.isNotEmpty()) {
                fallback.split(Regex("\\n\\s*\\n")).forEach { para ->
                    val clean = para.trim()
                    if (clean.isNotEmpty()) {
                        rawBlocks.add(RawBlock.Para(AnnotatedString(clean)))
                    }
                }
            }
        }

        val result = mutableListOf<NovelBlock>()
        var cursor = 0
        for (raw in rawBlocks) {
            when (raw) {
                RawBlock.Break -> {
                    result.add(NovelBlock.SceneBreak(cursor, cursor))
                }
                is RawBlock.Head -> {
                    val styled = applyTransforms(raw.content, bionicReading = false, searchQuery = searchQuery, highlightBg = highlightBg)
                    val len = styled.text.length
                    result.add(NovelBlock.Heading(raw.level, styled, cursor, cursor + len, styled.text))
                    cursor += len + 1
                }
                is RawBlock.Quote -> {
                    val styled = applyTransforms(raw.content, bionicReading = bionicReading, searchQuery = searchQuery, highlightBg = highlightBg)
                    val len = styled.text.length
                    result.add(NovelBlock.BlockQuote(styled, cursor, cursor + len, styled.text))
                    cursor += len + 1
                }
                is RawBlock.Para -> {
                    val styled = applyTransforms(raw.content, bionicReading = bionicReading, searchQuery = searchQuery, highlightBg = highlightBg)
                    val len = styled.text.length
                    result.add(NovelBlock.Paragraph(styled, cursor, cursor + len, styled.text))
                    cursor += len + 1
                }
            }
        }
        return result
    }

    private sealed interface RawBlock {
        data class Head(val level: Int, val content: AnnotatedString) : RawBlock
        data class Para(val content: AnnotatedString) : RawBlock
        data class Quote(val content: AnnotatedString) : RawBlock
        data object Break : RawBlock
    }

    private fun collectBlocks(container: Element, out: MutableList<RawBlock>) {
        val inlineBuffer = mutableListOf<Node>()

        fun flushInline() {
            if (inlineBuffer.isEmpty()) return
            val built = buildInline(inlineBuffer)
            inlineBuffer.clear()
            if (built.text.isNotBlank()) {
                out.add(RawBlock.Para(trimAnnotated(built)))
            }
        }

        for (child in container.childNodes()) {
            if (child is Element) {
                when (child.tagName().lowercase()) {
                    "h1", "h2", "h3", "h4", "h5", "h6" -> {
                        flushInline()
                        val level = child.tagName().substring(1).toIntOrNull() ?: 2
                        val built = trimAnnotated(buildInline(child.childNodes()))
                        if (built.text.isNotBlank()) out.add(RawBlock.Head(level, built))
                    }
                    "hr" -> {
                        flushInline()
                        out.add(RawBlock.Break)
                    }
                    "blockquote" -> {
                        flushInline()
                        val built = trimAnnotated(buildInline(child.childNodes()))
                        if (built.text.isNotBlank()) out.add(RawBlock.Quote(built))
                    }
                    "p", "li" -> {
                        flushInline()
                        val built = trimAnnotated(buildInline(child.childNodes()))
                        if (built.text.isNotBlank()) {
                            val trimmedText = built.text.trim()
                            if (trimmedText == "***" || trimmedText == "* * *" || trimmedText == "---") {
                                out.add(RawBlock.Break)
                            } else {
                                out.add(RawBlock.Para(built))
                            }
                        }
                    }
                    "div", "section", "article", "main", "header", "footer", "ul", "ol" -> {
                        flushInline()
                        collectBlocks(child, out)
                    }
                    else -> inlineBuffer.add(child)
                }
            } else {
                inlineBuffer.add(child)
            }
        }
        flushInline()
    }

    private fun buildInline(nodes: List<Node>): AnnotatedString = buildAnnotatedString {
        fun walk(node: Node) {
            when (node) {
                is TextNode -> {
                    val normalized = node.text().replace(Regex("\\s+"), " ")
                    append(normalized)
                }
                is Element -> {
                    when (node.tagName().lowercase()) {
                        "br" -> append("\n")
                        "b", "strong" -> {
                            pushStyle(SpanStyle(fontWeight = FontWeight.Bold))
                            node.childNodes().forEach(::walk)
                            pop()
                        }
                        "i", "em", "cite" -> {
                            pushStyle(SpanStyle(fontStyle = FontStyle.Italic))
                            node.childNodes().forEach(::walk)
                            pop()
                        }
                        "u" -> {
                            pushStyle(SpanStyle(textDecoration = TextDecoration.Underline))
                            node.childNodes().forEach(::walk)
                            pop()
                        }
                        "s", "del", "strike" -> {
                            pushStyle(SpanStyle(textDecoration = TextDecoration.LineThrough))
                            node.childNodes().forEach(::walk)
                            pop()
                        }
                        "code", "pre" -> {
                            pushStyle(SpanStyle(fontFamily = FontFamily.Monospace))
                            node.childNodes().forEach(::walk)
                            pop()
                        }
                        "ruby" -> {
                            val base = node.childNodes().filter { it !is Element || (it.tagName() != "rt" && it.tagName() != "rp") }
                            val rt = node.select("rt").text().trim()
                            base.forEach(::walk)
                            if (rt.isNotEmpty()) {
                                pushStyle(SpanStyle(fontStyle = FontStyle.Italic))
                                append(" ($rt)")
                                pop()
                            }
                        }
                        else -> node.childNodes().forEach(::walk)
                    }
                }
            }
        }
        nodes.forEach(::walk)
    }

    private fun trimAnnotated(src: AnnotatedString): AnnotatedString {
        val text = src.text
        var start = 0
        var end = text.length
        while (start < end && text[start].isWhitespace()) start++
        while (end > start && text[end - 1].isWhitespace()) end--
        if (start >= end) return AnnotatedString("")
        return src.subSequence(start, end)
    }

    private fun applyTransforms(
        src: AnnotatedString,
        bionicReading: Boolean,
        searchQuery: String,
        highlightBg: Color,
    ): AnnotatedString {
        if (!bionicReading && searchQuery.isBlank()) return src
        return buildAnnotatedString {
            append(src)
            val text = src.text
            if (bionicReading) {
                var i = 0
                while (i < text.length) {
                    if (text[i].isLetterOrDigit()) {
                        val wordStart = i
                        while (i < text.length && text[i].isLetterOrDigit()) i++
                        val wordLen = i - wordStart
                        val boldLen = when {
                            wordLen <= 1 -> 1
                            wordLen <= 3 -> 1
                            else -> ((wordLen * 0.42f).toInt()).coerceAtLeast(2)
                        }
                        addStyle(SpanStyle(fontWeight = FontWeight.Bold), wordStart, wordStart + boldLen)
                    } else {
                        i++
                    }
                }
            }
            val q = searchQuery.trim()
            if (q.isNotEmpty()) {
                var idx = text.indexOf(q, ignoreCase = true)
                while (idx >= 0) {
                    addStyle(SpanStyle(background = highlightBg), idx, idx + q.length)
                    idx = text.indexOf(q, startIndex = idx + q.length, ignoreCase = true)
                }
            }
        }
    }
}
