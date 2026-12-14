package kuroha.novel.addon

import androidx.annotation.Keep
import androidx.compose.runtime.Composable
import org.koitharu.kotatsu.novel.addon.EpubBook
import org.koitharu.kotatsu.novel.addon.NovelAddonConstants
import org.koitharu.kotatsu.novel.addon.NovelAddonEngine
import org.koitharu.kotatsu.novel.addon.NovelAddonEntryPoint
import org.koitharu.kotatsu.novel.addon.NovelDetails
import org.koitharu.kotatsu.novel.addon.NovelHostBridge
import org.koitharu.kotatsu.novel.addon.NovelItem
import org.koitharu.kotatsu.novel.addon.NovelPluginInfo
import org.koitharu.kotatsu.novel.addon.NovelReaderCallbacks
import org.koitharu.kotatsu.novel.addon.NovelReaderState
import java.io.File

@Keep
class KurohaNovelAddonEntryPoint : NovelAddonEntryPoint {
    override val apiVersion: Int = NovelAddonConstants.ADDON_API_VERSION
    override val versionName: String = BuildConfig.VERSION_NAME

    override fun createEngine(host: NovelHostBridge): NovelAddonEngine {
        return KurohaNovelEngineImpl(host)
    }
}

internal class KurohaNovelEngineImpl(
    private val host: NovelHostBridge,
) : NovelAddonEngine {

    private val pluginStore = LnPluginStore(host)
    private val jsHost = LnJsHost(host, pluginStore)
    private val epubEngine = EpubEngine(host)

    override suspend fun fetchRepoPlugins(repoUrl: String): List<NovelPluginInfo> =
        pluginStore.fetchRepoPlugins(repoUrl)

    override suspend fun installPlugin(plugin: NovelPluginInfo): Boolean =
        pluginStore.installPlugin(plugin)

    override suspend fun uninstallPlugin(pluginId: String): Boolean {
        jsHost.evict(pluginId)
        return pluginStore.uninstallPlugin(pluginId)
    }

    override fun getInstalledPlugins(): List<NovelPluginInfo> =
        pluginStore.getInstalledPlugins()

    override fun getRepoUrls(): List<String> =
        pluginStore.getRepoUrls()

    override fun addRepoUrl(url: String) =
        pluginStore.addRepoUrl(url)

    override fun removeRepoUrl(url: String) =
        pluginStore.removeRepoUrl(url)

    override suspend fun getPopular(pluginId: String, page: Int): List<NovelItem> =
        jsHost.getPopular(pluginId, page)

    override suspend fun search(pluginId: String, query: String, page: Int): List<NovelItem> =
        jsHost.search(pluginId, query, page)

    override suspend fun getDetails(pluginId: String, novelPath: String): NovelDetails =
        jsHost.getDetails(pluginId, novelPath)

    override suspend fun getChapterHtml(pluginId: String, chapterPath: String): String =
        jsHost.getChapterHtml(pluginId, chapterPath)

    override suspend fun parseEpub(file: File): EpubBook =
        epubEngine.parseEpub(file)

    override suspend fun readEpubChapterHtml(file: File, href: String): String =
        epubEngine.readChapterHtml(file, href)

    @Composable
    override fun NovelReaderScreen(
        state: NovelReaderState,
        callbacks: NovelReaderCallbacks,
    ) {
        KurohaNovelReaderScreen(
            host = host,
            state = state,
            callbacks = callbacks,
        )
    }

    override fun close() {
        jsHost.close()
    }
}
