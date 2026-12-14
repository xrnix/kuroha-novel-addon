package kuroha.novel.addon

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import org.koitharu.kotatsu.novel.addon.EpubBook
import org.koitharu.kotatsu.novel.addon.EpubChapterRef
import org.koitharu.kotatsu.novel.addon.NovelHostBridge
import java.io.File
import java.net.URLDecoder
import java.nio.charset.Charset
import java.util.zip.ZipFile

internal class EpubEngine(
    private val host: NovelHostBridge,
) {
    suspend fun parseEpub(file: File): EpubBook = withContext(Dispatchers.IO) {
        ZipFile(file).use { zip ->
            val isDrm = detectDrm(zip)
            if (isDrm) {
                return@withContext EpubBook(
                    title = file.nameWithoutExtension,
                    isDrmProtected = true,
                )
            }

            val containerXml = readZipText(zip, "META-INF/container.xml")
                ?: throw IllegalStateException("Invalid EPUB: missing META-INF/container.xml")
            val containerDoc = Jsoup.parse(containerXml, "", Parser.xmlParser())
            val opfPath = containerDoc.selectFirst("rootfile")?.attr("full-path")
                ?.takeIf { it.isNotBlank() }
                ?: throw IllegalStateException("Invalid EPUB: missing rootfile path")

            val opfDir = opfPath.substringBeforeLast('/', "")
            val opfXml = readZipText(zip, opfPath)
                ?: throw IllegalStateException("Invalid EPUB: missing OPF at $opfPath")
            val opfDoc = Jsoup.parse(opfXml, "", Parser.xmlParser())

            val title = opfDoc.selectFirst("metadata > dc|title, metadata > title")?.text()
                ?.takeIf { it.isNotBlank() } ?: file.nameWithoutExtension
            val author = opfDoc.selectFirst("metadata > dc|creator, metadata > creator")?.text()
                ?.takeIf { it.isNotBlank() }
            val description = opfDoc.selectFirst("metadata > dc|description, metadata > description")?.text()
                ?.takeIf { it.isNotBlank() }

            val manifestById = linkedMapOf<String, ManifestItem>()
            opfDoc.select("manifest > item").forEach { el ->
                val id = el.attr("id")
                val href = el.attr("href")
                if (id.isNotBlank() && href.isNotBlank()) {
                    manifestById[id] = ManifestItem(
                        id = id,
                        href = resolvePath(opfDir, href),
                        mediaType = el.attr("media-type"),
                        properties = el.attr("properties"),
                    )
                }
            }

            val coverBytes = extractCoverBytes(zip, opfDoc, manifestById)

            val navItem = manifestById.values.firstOrNull {
                it.properties.split(Regex("\\s+")).contains("nav")
            }
            val ncxId = opfDoc.selectFirst("spine")?.attr("toc")?.takeIf { it.isNotBlank() }
            val ncxItem = ncxId?.let { manifestById[it] }
                ?: manifestById.values.firstOrNull { it.mediaType == "application/x-dtbncx+xml" }

            val tocChapters = when {
                navItem != null -> parseEpub3Nav(zip, navItem.href)
                ncxItem != null -> parseEpub2Ncx(zip, ncxItem.href)
                else -> emptyList()
            }

            val chapters = if (tocChapters.isNotEmpty()) {
                tocChapters
            } else {
                // Fallback to spine order if ToC is missing
                opfDoc.select("spine > itemref").mapIndexedNotNull { idx, itemRef ->
                    val idref = itemRef.attr("idref")
                    val item = manifestById[idref] ?: return@mapIndexedNotNull null
                    EpubChapterRef(
                        title = "Chapter ${idx + 1}",
                        href = item.href,
                        depth = 0,
                    )
                }
            }

            EpubBook(
                title = title,
                author = author,
                description = description,
                coverBytes = coverBytes,
                chapters = chapters,
                isDrmProtected = false,
            )
        }
    }

    suspend fun readChapterHtml(file: File, href: String): String = withContext(Dispatchers.IO) {
        val cleanHref = href.substringBefore('#')
        ZipFile(file).use { zip ->
            val raw = readZipText(zip, cleanHref)
                ?: throw IllegalStateException("Chapter not found in EPUB: $cleanHref")
            val doc = Jsoup.parse(raw)
            doc.select("script, style, noscript").remove()
            doc.body()?.html()?.ifBlank { raw } ?: raw
        }
    }

    private fun detectDrm(zip: ZipFile): Boolean {
        val enc = readZipText(zip, "META-INF/encryption.xml") ?: return false
        val doc = Jsoup.parse(enc, "", Parser.xmlParser())
        val encrypted = doc.select("EncryptedData")
        if (encrypted.isEmpty()) return false
        // Allow standard font obfuscation (IDPF / Adobe font mangling), refuse real content DRM.
        return encrypted.any { el ->
            val algo = el.selectFirst("EncryptionMethod")?.attr("Algorithm").orEmpty()
            !algo.contains("font", ignoreCase = true) && !algo.contains("idpf.org/2008/embedding", ignoreCase = true)
        }
    }

    private fun extractCoverBytes(
        zip: ZipFile,
        opfDoc: org.jsoup.nodes.Document,
        manifest: Map<String, ManifestItem>,
    ): ByteArray? {
        val coverItem = manifest.values.firstOrNull {
            it.properties.split(Regex("\\s+")).contains("cover-image")
        } ?: opfDoc.selectFirst("meta[name=cover]")?.attr("content")?.let { manifest[it] }
            ?: manifest.values.firstOrNull {
                it.id.contains("cover", ignoreCase = true) && it.mediaType.startsWith("image/")
            }
        val path = coverItem?.href ?: return null
        val entry = findZipEntry(zip, path) ?: return null
        return runCatching { zip.getInputStream(entry).use { it.readBytes() } }.getOrNull()
    }

    private fun parseEpub3Nav(zip: ZipFile, navHref: String): List<EpubChapterRef> {
        val html = readZipText(zip, navHref) ?: return emptyList()
        val navDir = navHref.substringBeforeLast('/', "")
        val doc = Jsoup.parse(html)
        val tocNav = doc.selectFirst("nav[epub|type=toc], nav[role=doc-toc], nav") ?: return emptyList()
        val out = mutableListOf<EpubChapterRef>()
        fun walkList(ol: org.jsoup.nodes.Element, depth: Int) {
            ol.children().filter { it.tagName().equals("li", ignoreCase = true) }.forEach { li ->
                val a = li.children().firstOrNull { it.tagName().equals("a", ignoreCase = true) }
                    ?: li.selectFirst("a")
                val href = a?.attr("href")?.takeIf { it.isNotBlank() }
                val label = a?.text()?.trim()?.takeIf { it.isNotBlank() }
                if (href != null && label != null) {
                    out.add(EpubChapterRef(title = label, href = resolvePath(navDir, href), depth = depth))
                }
                li.children().filter { it.tagName().equals("ol", ignoreCase = true) }.forEach { nested ->
                    walkList(nested, depth + 1)
                }
            }
        }
        tocNav.selectFirst("ol")?.let { walkList(it, 0) }
        return out
    }

    private fun parseEpub2Ncx(zip: ZipFile, ncxHref: String): List<EpubChapterRef> {
        val xml = readZipText(zip, ncxHref) ?: return emptyList()
        val ncxDir = ncxHref.substringBeforeLast('/', "")
        val doc = Jsoup.parse(xml, "", Parser.xmlParser())
        val out = mutableListOf<EpubChapterRef>()
        fun walkPoints(parent: org.jsoup.nodes.Element, depth: Int) {
            parent.children().filter { it.tagName().equals("navPoint", ignoreCase = true) }.forEach { np ->
                val label = np.selectFirst("> navLabel > text")?.text()?.trim().orEmpty()
                val src = np.selectFirst("> content")?.attr("src").orEmpty()
                if (label.isNotBlank() && src.isNotBlank()) {
                    out.add(EpubChapterRef(title = label, href = resolvePath(ncxDir, src), depth = depth))
                }
                walkPoints(np, depth + 1)
            }
        }
        doc.selectFirst("navMap")?.let { walkPoints(it, 0) }
        return out
    }

    private fun resolvePath(baseDir: String, relativeHref: String): String {
        val decoded = runCatching { URLDecoder.decode(relativeHref, "UTF-8") }.getOrDefault(relativeHref)
        val combined = if (baseDir.isEmpty() || decoded.startsWith("/")) {
            decoded.trimStart('/')
        } else {
            "$baseDir/$decoded"
        }
        val parts = ArrayDeque<String>()
        combined.split('/').forEach { seg ->
            when (seg) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty()) parts.removeLast()
                else -> parts.addLast(seg)
            }
        }
        return parts.joinToString("/")
    }

    private fun findZipEntry(zip: ZipFile, path: String) =
        zip.getEntry(path)
            ?: zip.getEntry(runCatching { URLDecoder.decode(path, "UTF-8") }.getOrDefault(path))
            ?: zip.entries().asSequence().firstOrNull { it.name.equals(path, ignoreCase = true) }

    private fun readZipText(zip: ZipFile, path: String): String? {
        val entry = findZipEntry(zip, path) ?: return null
        val bytes = zip.getInputStream(entry).use { it.readBytes() }
        return decodeSmartCharset(bytes)
    }

    private fun decodeSmartCharset(bytes: ByteArray): String {
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        }
        val head = String(bytes, 0, minOf(bytes.size, 512), Charsets.ISO_8859_1)
        val declared = Regex("encoding=[\"']([^\"']+)[\"']|charset=([A-Za-z0-9._-]+)", RegexOption.IGNORE_CASE)
            .find(head)?.let { it.groupValues[1].ifBlank { it.groupValues[2] } }
        if (!declared.isNullOrBlank()) {
            runCatching { return String(bytes, Charset.forName(declared)) }
        }
        return String(bytes, Charsets.UTF_8)
    }

    private data class ManifestItem(
        val id: String,
        val href: String,
        val mediaType: String,
        val properties: String,
    )
}
