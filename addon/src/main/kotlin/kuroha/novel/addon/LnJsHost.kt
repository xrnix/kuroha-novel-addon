package kuroha.novel.addon

import androidx.annotation.Keep
import app.cash.quickjs.QuickJs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.koitharu.kotatsu.novel.addon.NovelChapterItem
import org.koitharu.kotatsu.novel.addon.NovelDetails
import org.koitharu.kotatsu.novel.addon.NovelHostBridge
import org.koitharu.kotatsu.novel.addon.NovelItem
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

internal class LnJsHost(
    private val host: NovelHostBridge,
    private val pluginStore: LnPluginStore,
) {
    private val mutex = Mutex()

    fun evict(pluginId: String) {
        // Stateless per-call QuickJS instances keep memory low and avoid cross-plugin leaks.
    }

    fun close() = Unit

    suspend fun getPopular(pluginId: String, page: Int): List<NovelItem> {
        val json = invokePlugin(
            pluginId = pluginId,
            callJs = "plugin.popularNovels($page, { showLatestNovels: false, filters: {} })",
        )
        return parseNovelList(json)
    }

    suspend fun search(pluginId: String, query: String, page: Int): List<NovelItem> {
        val q = JSONObject.quote(query)
        val json = invokePlugin(
            pluginId = pluginId,
            callJs = "plugin.searchNovels($q, $page)",
        )
        return parseNovelList(json)
    }

    suspend fun getDetails(pluginId: String, novelPath: String): NovelDetails {
        val p = JSONObject.quote(novelPath)
        val json = invokePlugin(
            pluginId = pluginId,
            callJs = "plugin.parseNovel($p)",
        )
        val obj = JSONObject(json)
        val chaptersArr = obj.optJSONArray("chapters") ?: JSONArray()
        val chapters = buildList(chaptersArr.length()) {
            for (i in 0 until chaptersArr.length()) {
                val c = chaptersArr.optJSONObject(i) ?: continue
                val path = c.optString("path").ifBlank { c.optString("url") }
                if (path.isBlank()) continue
                add(
                    NovelChapterItem(
                        name = c.optString("name", "Chapter ${i + 1}"),
                        path = path,
                        releaseTime = c.optString("releaseTime").takeIf { it.isNotBlank() && it != "null" },
                        chapterNumber = c.optDouble("chapterNumber", Double.NaN)
                            .takeUnless { it.isNaN() }?.toFloat(),
                    ),
                )
            }
        }
        val genres = obj.optString("genres")
            .split(',', ';')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        return NovelDetails(
            name = obj.optString("name", "Unknown"),
            path = obj.optString("path", novelPath),
            cover = obj.optString("cover", ""),
            author = obj.optString("author").takeIf { it.isNotBlank() && it != "null" },
            status = obj.optString("status").takeIf { it.isNotBlank() && it != "null" },
            summary = obj.optString("summary").takeIf { it.isNotBlank() && it != "null" },
            genres = genres,
            chapters = chapters,
        )
    }

    suspend fun getChapterHtml(pluginId: String, chapterPath: String): String {
        val p = JSONObject.quote(chapterPath)
        val raw = invokePlugin(
            pluginId = pluginId,
            callJs = "plugin.parseChapter($p)",
        )
        return runCatching { JSONObject("{\"v\":$raw}").optString("v", raw) }.getOrDefault(raw)
    }

    private fun parseNovelList(json: String): List<NovelItem> {
        val arr = JSONArray(json)
        return buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val path = obj.optString("path").ifBlank { obj.optString("url") }
                val name = obj.optString("name")
                if (path.isBlank() || name.isBlank()) continue
                add(
                    NovelItem(
                        name = name,
                        path = path,
                        cover = obj.optString("cover", ""),
                    ),
                )
            }
        }
    }

    private suspend fun invokePlugin(pluginId: String, callJs: String): String = withContext(Dispatchers.IO) {
        val script = pluginStore.getScriptOrNull(pluginId)
            ?: throw IllegalStateException("Novel plugin '$pluginId' is not installed")
        mutex.withLock {
            val bridge = NativeJsBridge(host)
            QuickJs.create().use { qjs ->
                qjs.set("__kurohaBridge", JsBridgeApi::class.java, bridge)
                qjs.evaluate(HOST_PRELUDE_JS, "kuroha-ln-prelude.js")
                qjs.evaluate(
                    """
                    var exports = {};
                    var module = { exports: exports };
                    $script
                    var __plugin = (module.exports && module.exports.default) ? module.exports.default : (exports.default || module.exports || exports);
                    if (typeof __plugin === 'function') { __plugin = new __plugin(); }
                    globalThis.__activePlugin = __plugin;
                    """.trimIndent(),
                    "$pluginId.js",
                )
                qjs.evaluate(
                    """
                    (function() {
                        var plugin = globalThis.__activePlugin;
                        var res = $callJs;
                        if (res && typeof res.then === 'function') {
                            res.then(
                                function(v) { __kurohaBridge.finishOk(JSON.stringify(v)); },
                                function(e) { __kurohaBridge.finishErr(String(e && e.message ? e.message : e)); }
                            );
                        } else {
                            __kurohaBridge.finishOk(JSON.stringify(res));
                        }
                    })();
                    """.trimIndent(),
                    "kuroha-ln-call.js",
                )
                bridge.resultError?.let { throw IllegalStateException("Plugin $pluginId error: $it") }
                bridge.resultOk ?: throw IllegalStateException("Plugin $pluginId returned no result")
            }
        }
    }

    @Keep
    interface JsBridgeApi {
        fun httpFetch(url: String, method: String, headersJson: String, body: String?): String
        fun domLoad(html: String): Int
        fun domSelect(docId: Int, nodeIdsJson: String, selector: String): String
        fun domText(docId: Int, nodeIdsJson: String): String
        fun domHtml(docId: Int, nodeIdsJson: String): String
        fun domAttr(docId: Int, nodeIdsJson: String, attrName: String): String?
        fun domRemove(docId: Int, nodeIdsJson: String)
        fun domChildren(docId: Int, nodeIdsJson: String): String
        fun domParent(docId: Int, nodeIdsJson: String): String
        fun domNext(docId: Int, nodeIdsJson: String): String
        fun domPrev(docId: Int, nodeIdsJson: String): String
        fun urlEncode(value: String): String
        fun log(msg: String)
        fun finishOk(json: String)
        fun finishErr(error: String)
    }

    private class NativeJsBridge(
        private val host: NovelHostBridge,
    ) : JsBridgeApi {
        private val docSeq = AtomicInteger(1)
        private val docs = ConcurrentHashMap<Int, Document>()
        private val nodeSeq = AtomicInteger(1)
        private val nodes = ConcurrentHashMap<Int, Element>()
        var resultOk: String? = null
        var resultError: String? = null

        override fun httpFetch(url: String, method: String, headersJson: String, body: String?): String {
            return runCatching {
                val builder = Request.Builder().url(url)
                val headersObj = runCatching { JSONObject(headersJson) }.getOrNull()
                var contentType: String? = null
                headersObj?.keys()?.forEach { k ->
                    val v = headersObj.optString(k)
                    if (k.equals("Content-Type", ignoreCase = true)) contentType = v
                    builder.header(k, v)
                }
                val m = method.uppercase().ifBlank { "GET" }
                if (m != "GET" && m != "HEAD") {
                    val reqBody = (body ?: "").toRequestBody(
                        (contentType ?: "application/x-www-form-urlencoded").toMediaTypeOrNull(),
                    )
                    builder.method(m, reqBody)
                }
                host.httpClient.newCall(builder.build()).execute().use { resp ->
                    JSONObject().apply {
                        put("ok", resp.isSuccessful)
                        put("status", resp.code)
                        put("url", resp.request.url.toString())
                        put("body", resp.body?.string().orEmpty())
                    }.toString()
                }
            }.getOrElse { err ->
                JSONObject().apply {
                    put("ok", false)
                    put("status", 0)
                    put("url", url)
                    put("body", "")
                    put("error", err.message ?: "Network error")
                }.toString()
            }
        }

        override fun domLoad(html: String): Int {
            val id = docSeq.getAndIncrement()
            docs[id] = Jsoup.parse(html)
            return id
        }

        private fun resolveNodes(docId: Int, nodeIdsJson: String): List<Element> {
            val arr = JSONArray(nodeIdsJson)
            if (arr.length() == 0) return emptyList()
            val out = mutableListOf<Element>()
            for (i in 0 until arr.length()) {
                val nid = arr.optInt(i, -1)
                if (nid == 0) {
                    docs[docId]?.let { out.add(it) }
                } else {
                    nodes[nid]?.let { out.add(it) }
                }
            }
            return out
        }

        private fun registerElements(elements: Collection<Element>): String {
            val arr = JSONArray()
            elements.forEach { el ->
                val id = nodeSeq.getAndIncrement()
                nodes[id] = el
                arr.put(id)
            }
            return arr.toString()
        }

        override fun domSelect(docId: Int, nodeIdsJson: String, selector: String): String {
            val roots = resolveNodes(docId, nodeIdsJson)
            val matched = LinkedHashSet<Element>()
            roots.forEach { root ->
                runCatching { matched.addAll(root.select(selector)) }
            }
            return registerElements(matched)
        }

        override fun domText(docId: Int, nodeIdsJson: String): String =
            resolveNodes(docId, nodeIdsJson).joinToString("") { it.text() }

        override fun domHtml(docId: Int, nodeIdsJson: String): String =
            resolveNodes(docId, nodeIdsJson).firstOrNull()?.html().orEmpty()

        override fun domAttr(docId: Int, nodeIdsJson: String, attrName: String): String? {
            val first = resolveNodes(docId, nodeIdsJson).firstOrNull() ?: return null
            return if (first.hasAttr(attrName)) first.attr(attrName) else null
        }

        override fun domRemove(docId: Int, nodeIdsJson: String) {
            resolveNodes(docId, nodeIdsJson).forEach { it.remove() }
        }

        override fun domChildren(docId: Int, nodeIdsJson: String): String {
            val out = LinkedHashSet<Element>()
            resolveNodes(docId, nodeIdsJson).forEach { out.addAll(it.children()) }
            return registerElements(out)
        }

        override fun domParent(docId: Int, nodeIdsJson: String): String {
            val out = LinkedHashSet<Element>()
            resolveNodes(docId, nodeIdsJson).forEach { it.parent()?.let(out::add) }
            return registerElements(out)
        }

        override fun domNext(docId: Int, nodeIdsJson: String): String {
            val out = LinkedHashSet<Element>()
            resolveNodes(docId, nodeIdsJson).forEach { it.nextElementSibling()?.let(out::add) }
            return registerElements(out)
        }

        override fun domPrev(docId: Int, nodeIdsJson: String): String {
            val out = LinkedHashSet<Element>()
            resolveNodes(docId, nodeIdsJson).forEach { it.previousElementSibling()?.let(out::add) }
            return registerElements(out)
        }

        override fun urlEncode(value: String): String =
            runCatching { URLEncoder.encode(value, "UTF-8") }.getOrDefault(value)

        override fun log(msg: String) {
            host.log("LnJsPlugin", msg)
        }

        override fun finishOk(json: String) {
            resultOk = json
        }

        override fun finishErr(error: String) {
            resultError = error
        }
    }

    companion object {
        private val HOST_PRELUDE_JS = """
            var console = {
                log: function() { __kurohaBridge.log(Array.prototype.slice.call(arguments).join(' ')); },
                warn: function() { __kurohaBridge.log(Array.prototype.slice.call(arguments).join(' ')); },
                error: function() { __kurohaBridge.log(Array.prototype.slice.call(arguments).join(' ')); }
            };

            function __fetchApi(url, init) {
                init = init || {};
                var method = init.method || 'GET';
                var headers = init.headers || {};
                var body = init.body != null ? String(init.body) : null;
                var raw = JSON.parse(__kurohaBridge.httpFetch(String(url), String(method), JSON.stringify(headers), body));
                return Promise.resolve({
                    ok: !!raw.ok,
                    status: raw.status || 0,
                    url: raw.url || url,
                    text: function() { return Promise.resolve(raw.body || ''); },
                    json: function() { return Promise.resolve(JSON.parse(raw.body || '{}')); }
                });
            }

            function __fetchText(url, init) {
                return __fetchApi(url, init).then(function(r) { return r.text(); });
            }

            function __makeCheerioSelection(docId, ids) {
                var sel = {
                    _docId: docId,
                    _ids: ids,
                    length: ids.length,
                    text: function() { return __kurohaBridge.domText(docId, JSON.stringify(ids)); },
                    html: function() { return __kurohaBridge.domHtml(docId, JSON.stringify(ids)); },
                    attr: function(name) { return __kurohaBridge.domAttr(docId, JSON.stringify(ids), String(name)); },
                    find: function(q) {
                        var next = JSON.parse(__kurohaBridge.domSelect(docId, JSON.stringify(ids), String(q)));
                        return __makeCheerioSelection(docId, next);
                    },
                    children: function(q) {
                        var next = JSON.parse(__kurohaBridge.domChildren(docId, JSON.stringify(ids)));
                        var res = __makeCheerioSelection(docId, next);
                        return q ? res.find(q) : res;
                    },
                    parent: function() {
                        var next = JSON.parse(__kurohaBridge.domParent(docId, JSON.stringify(ids)));
                        return __makeCheerioSelection(docId, next);
                    },
                    next: function() {
                        var next = JSON.parse(__kurohaBridge.domNext(docId, JSON.stringify(ids)));
                        return __makeCheerioSelection(docId, next);
                    },
                    prev: function() {
                        var next = JSON.parse(__kurohaBridge.domPrev(docId, JSON.stringify(ids)));
                        return __makeCheerioSelection(docId, next);
                    },
                    first: function() { return __makeCheerioSelection(docId, ids.length ? [ids[0]] : []); },
                    last: function() { return __makeCheerioSelection(docId, ids.length ? [ids[ids.length - 1]] : []); },
                    eq: function(i) {
                        var idx = i < 0 ? ids.length + i : i;
                        return __makeCheerioSelection(docId, (idx >= 0 && idx < ids.length) ? [ids[idx]] : []);
                    },
                    remove: function() {
                        __kurohaBridge.domRemove(docId, JSON.stringify(ids));
                        return sel;
                    },
                    each: function(cb) {
                        for (var i = 0; i < ids.length; i++) {
                            var el = { _docId: docId, _id: ids[i] };
                            if (cb.call(el, i, el) === false) break;
                        }
                        return sel;
                    },
                    map: function(cb) {
                        var out = [];
                        for (var i = 0; i < ids.length; i++) {
                            var el = { _docId: docId, _id: ids[i] };
                            var v = cb.call(el, i, el);
                            if (v != null) out.push(v);
                        }
                        return { get: function() { return out; }, toArray: function() { return out; } };
                    },
                    toArray: function() {
                        return ids.map(function(id) { return { _docId: docId, _id: id }; });
                    },
                    get: function(i) {
                        if (i == null) return sel.toArray();
                        return ids[i] != null ? { _docId: docId, _id: ids[i] } : undefined;
                    }
                };
                return sel;
            }

            var __cheerioLib = {
                load: function(html) {
                    var docId = __kurohaBridge.domLoad(String(html || ''));
                    var dollar = function(selector, context) {
                        if (selector && typeof selector === 'object') {
                            if (selector._ids) return selector;
                            if (selector._id != null) return __makeCheerioSelection(selector._docId || docId, [selector._id]);
                        }
                        var rootIds = context && context._ids ? context._ids : [0];
                        var ids = JSON.parse(__kurohaBridge.domSelect(docId, JSON.stringify(rootIds), String(selector || '*')));
                        return __makeCheerioSelection(docId, ids);
                    };
                    dollar.html = function() { return __kurohaBridge.domHtml(docId, '[0]'); };
                    dollar.root = function() { return __makeCheerioSelection(docId, [0]); };
                    return dollar;
                }
            };

            var __dayjs = function(input) {
                var d = input ? new Date(input) : new Date();
                var api = {
                    format: function() { return isNaN(d.getTime()) ? '' : d.toISOString().slice(0, 10); },
                    toISOString: function() { return isNaN(d.getTime()) ? '' : d.toISOString(); },
                    subtract: function(n, unit) {
                        var ms = 0;
                        var u = String(unit || '').toLowerCase();
                        if (u.indexOf('day') === 0) ms = n * 86400000;
                        else if (u.indexOf('hour') === 0) ms = n * 3600000;
                        else if (u.indexOf('min') === 0) ms = n * 60000;
                        else if (u.indexOf('week') === 0) ms = n * 604800000;
                        else if (u.indexOf('month') === 0) ms = n * 2592000000;
                        else if (u.indexOf('year') === 0) ms = n * 31536000000;
                        return __dayjs(new Date(d.getTime() - ms));
                    },
                    valueOf: function() { return d.getTime(); }
                };
                return api;
            };
            __dayjs.extend = function() {};

            var __modules = {
                'cheerio': __cheerioLib,
                'dayjs': __dayjs,
                'urlencode': { encode: function(s) { return __kurohaBridge.urlEncode(String(s || '')); } },
                '@libs/fetch': { fetchApi: __fetchApi, fetchText: __fetchText, fetchFile: __fetchText },
                '@libs/novelStatus': {
                    NovelStatus: {
                        Unknown: 'Unknown',
                        Ongoing: 'Ongoing',
                        Completed: 'Completed',
                        Licensed: 'Licensed',
                        PublishingFinished: 'Publishing Finished',
                        Cancelled: 'Cancelled',
                        OnHiatus: 'On Hiatus'
                    }
                },
                '@libs/filterInputs': {
                    FilterTypes: {
                        TextInput: 'Text',
                        Picker: 'Picker',
                        CheckboxGroup: 'Checkbox',
                        ExcludableCheckboxGroup: 'XCheckbox',
                        Switch: 'Switch'
                    }
                },
                '@libs/defaultCover': { defaultCover: '' },
                '@libs/isAbsoluteUrl': { isUrlAbsolute: function(u) { return /^https?:\/\//i.test(String(u || '')); } }
            };

            function require(name) {
                if (__modules[name]) return __modules[name];
                return {};
            }
            globalThis.fetchApi = __fetchApi;
            globalThis.fetchText = __fetchText;
        """.trimIndent()
    }
}
