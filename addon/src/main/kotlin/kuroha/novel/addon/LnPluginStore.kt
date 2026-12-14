package kuroha.novel.addon

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.koitharu.kotatsu.novel.addon.NovelAddonConstants
import org.koitharu.kotatsu.novel.addon.NovelHostBridge
import org.koitharu.kotatsu.novel.addon.NovelPluginInfo
import java.io.File
import java.io.IOException

internal class LnPluginStore(
    private val host: NovelHostBridge,
) {
    private val rootDir = File(host.addonDataDir, "lnreader").apply { mkdirs() }
    private val scriptsDir = File(rootDir, "scripts").apply { mkdirs() }
    private val installedFile = File(rootDir, "installed_plugins.json")
    private val reposFile = File(rootDir, "repos.json")

    fun getRepoUrls(): List<String> {
        if (!reposFile.exists()) {
            return listOf(NovelAddonConstants.DEFAULT_LNREADER_REPO)
        }
        return runCatching {
            val arr = JSONArray(reposFile.readText())
            buildList {
                for (i in 0 until arr.length()) {
                    val u = arr.optString(i).trim()
                    if (u.isNotEmpty()) add(u)
                }
            }.ifEmpty { listOf(NovelAddonConstants.DEFAULT_LNREADER_REPO) }
        }.getOrElse { listOf(NovelAddonConstants.DEFAULT_LNREADER_REPO) }
    }

    fun addRepoUrl(url: String) {
        val clean = url.trim()
        if (clean.isEmpty()) return
        val current = getRepoUrls().toMutableList()
        if (clean !in current) {
            current.add(clean)
            saveRepoUrls(current)
        }
    }

    fun removeRepoUrl(url: String) {
        val current = getRepoUrls().filterNot { it == url }
        saveRepoUrls(current.ifEmpty { listOf(NovelAddonConstants.DEFAULT_LNREADER_REPO) })
    }

    private fun saveRepoUrls(urls: List<String>) {
        val arr = JSONArray()
        urls.forEach { arr.put(it) }
        reposFile.writeText(arr.toString(2))
    }

    suspend fun fetchRepoPlugins(repoUrl: String): List<NovelPluginInfo> = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(repoUrl).build()
        val body = host.httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("Repo HTTP ${resp.code}")
            resp.body?.string().orEmpty()
        }
        val installedIds = getInstalledPlugins().map { it.id }.toSet()
        val arr = JSONArray(body)
        buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id").trim()
                val name = obj.optString("name").trim()
                val scriptUrl = obj.optString("url").trim()
                if (id.isEmpty() || name.isEmpty() || scriptUrl.isEmpty()) continue
                add(
                    NovelPluginInfo(
                        id = id,
                        name = name,
                        lang = obj.optString("lang", "English"),
                        version = obj.optString("version", "1.0.0"),
                        site = obj.optString("site", ""),
                        iconUrl = obj.optString("iconUrl", ""),
                        scriptUrl = scriptUrl,
                        isInstalled = id in installedIds,
                    ),
                )
            }
        }
    }

    suspend fun installPlugin(plugin: NovelPluginInfo): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder().url(plugin.scriptUrl).build()
            val script = host.httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("Script HTTP ${resp.code}")
                resp.body?.string().orEmpty()
            }
            if (script.isBlank()) throw IOException("Empty plugin script")
            scriptFile(plugin.id).writeText(script)
            val current = getInstalledPlugins().filterNot { it.id == plugin.id }.toMutableList()
            current.add(plugin.copy(isInstalled = true))
            saveInstalledPlugins(current)
            true
        }.onFailure {
            host.log("LnPluginStore", "Failed to install ${plugin.id}", it)
        }.getOrDefault(false)
    }

    fun uninstallPlugin(pluginId: String): Boolean {
        scriptFile(pluginId).delete()
        val updated = getInstalledPlugins().filterNot { it.id == pluginId }
        saveInstalledPlugins(updated)
        return true
    }

    fun getInstalledPlugins(): List<NovelPluginInfo> {
        if (!installedFile.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(installedFile.readText())
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id")
                    if (id.isEmpty() || !scriptFile(id).exists()) continue
                    add(
                        NovelPluginInfo(
                            id = id,
                            name = obj.optString("name", id),
                            lang = obj.optString("lang", "English"),
                            version = obj.optString("version", "1.0.0"),
                            site = obj.optString("site", ""),
                            iconUrl = obj.optString("iconUrl", ""),
                            scriptUrl = obj.optString("scriptUrl", ""),
                            isInstalled = true,
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun getScriptOrNull(pluginId: String): String? {
        val f = scriptFile(pluginId)
        return if (f.exists()) f.readText() else null
    }

    private fun scriptFile(pluginId: String): File {
        val safe = pluginId.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return File(scriptsDir, "$safe.js")
    }

    private fun saveInstalledPlugins(plugins: List<NovelPluginInfo>) {
        val arr = JSONArray()
        plugins.forEach { p ->
            arr.put(
                JSONObject().apply {
                    put("id", p.id)
                    put("name", p.name)
                    put("lang", p.lang)
                    put("version", p.version)
                    put("site", p.site)
                    put("iconUrl", p.iconUrl)
                    put("scriptUrl", p.scriptUrl)
                },
            )
        }
        installedFile.writeText(arr.toString(2))
    }
}
