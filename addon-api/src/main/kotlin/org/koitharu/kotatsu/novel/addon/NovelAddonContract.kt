package org.koitharu.kotatsu.novel.addon

import android.content.Context
import androidx.annotation.Keep
import androidx.compose.runtime.Composable
import okhttp3.OkHttpClient
import java.io.File

@Keep
object NovelAddonConstants {
	const val ADDON_API_VERSION = 1
	const val ENTRY_POINT_CLASS = "kuroha.novel.addon.KurohaNovelAddonEntryPoint"
	const val GITHUB_RELEASES_API = "https://api.github.com/repos/xrnix/kuroha-novel-addon/releases/latest"
	const val ASSET_APK_NAME = "kuroha-novel-addon.apk"
	const val ASSET_CHECKSUMS_NAME = "checksums.sha256"
	const val DEFAULT_LNREADER_REPO =
		"https://raw.githubusercontent.com/LNReader/lnreader-plugins/plugins/v3.0.0/.dist/plugins.min.json"
}

@Keep
interface NovelAddonEntryPoint {
	val apiVersion: Int
	val versionName: String
	fun createEngine(host: NovelHostBridge): NovelAddonEngine
}

@Keep
interface NovelHostBridge {
	val appContext: Context
	val httpClient: OkHttpClient
	val addonDataDir: File
	fun log(tag: String, message: String, error: Throwable? = null)
}

@Keep
data class NovelPluginInfo(
	val id: String,
	val name: String,
	val lang: String,
	val version: String,
	val site: String,
	val iconUrl: String,
	val scriptUrl: String,
	val isInstalled: Boolean = false,
)

@Keep
data class NovelItem(
	val name: String,
	val path: String,
	val cover: String,
)

@Keep
data class NovelChapterItem(
	val name: String,
	val path: String,
	val releaseTime: String? = null,
	val chapterNumber: Float? = null,
	val depth: Int = 0,
)

@Keep
data class NovelDetails(
	val name: String,
	val path: String,
	val cover: String,
	val author: String? = null,
	val status: String? = null,
	val summary: String? = null,
	val genres: List<String> = emptyList(),
	val chapters: List<NovelChapterItem> = emptyList(),
)

@Keep
data class EpubChapterRef(
	val title: String,
	val href: String,
	val depth: Int = 0,
)

@Keep
data class EpubBook(
	val title: String,
	val author: String? = null,
	val description: String? = null,
	val coverBytes: ByteArray? = null,
	val chapters: List<EpubChapterRef> = emptyList(),
	val isDrmProtected: Boolean = false,
)

@Keep
data class NovelReaderState(
	val bookTitle: String,
	val chapterTitle: String,
	val chapterIndex: Int,
	val chapters: List<NovelChapterItem>,
	val htmlContent: String?,
	val isLoading: Boolean,
	val errorMessage: String? = null,
	val initialCharOffset: Int = 0,
	val baseUrl: String? = null,
)

@Keep
interface NovelReaderCallbacks {
	fun onBack()
	fun onSelectChapter(index: Int)
	fun onCharOffsetChanged(chapterIndex: Int, charOffset: Int, progressFraction: Float)
	fun onRetry()
	fun onPickCustomFont(onFontPicked: (String?) -> Unit)
}

@Keep
interface NovelAddonEngine {
	suspend fun fetchRepoPlugins(repoUrl: String): List<NovelPluginInfo>
	suspend fun installPlugin(plugin: NovelPluginInfo): Boolean
	suspend fun uninstallPlugin(pluginId: String): Boolean
	fun getInstalledPlugins(): List<NovelPluginInfo>
	fun getRepoUrls(): List<String>
	fun addRepoUrl(url: String)
	fun removeRepoUrl(url: String)

	suspend fun getPopular(pluginId: String, page: Int): List<NovelItem>
	suspend fun search(pluginId: String, query: String, page: Int): List<NovelItem>
	suspend fun getDetails(pluginId: String, novelPath: String): NovelDetails
	suspend fun getChapterHtml(pluginId: String, chapterPath: String): String

	suspend fun parseEpub(file: File): EpubBook
	suspend fun readEpubChapterHtml(file: File, href: String): String

	@Composable
	fun NovelReaderScreen(
		state: NovelReaderState,
		callbacks: NovelReaderCallbacks,
	)

	fun close()
}
