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
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.select.NodeTraversor
import org.jsoup.select.NodeVisitor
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

    fun evict(pluginId: String) = Unit

    fun close() = Unit

    suspend fun getPopular(pluginId: String, page: Int): List<NovelItem> {
        val json = invokePlugin(
            pluginId = pluginId,
            callJs = "plugin.popularNovels($page, { showLatestNovels: false, filters: __cloneFilters(plugin.filters) })",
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
                        try {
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
                            globalThis.__flushMicrotasks();
                        } catch (e) {
                            __kurohaBridge.finishErr(String(e && e.message ? e.message : e));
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
        fun domOuterHtml(docId: Int, nodeIdsJson: String): String
        fun domAttr(docId: Int, nodeIdsJson: String, attrName: String): String?
        fun domSetAttr(docId: Int, nodeIdsJson: String, attrName: String, value: String)
        fun domRemove(docId: Int, nodeIdsJson: String)
        fun domEmpty(docId: Int, nodeIdsJson: String)
        fun domChildren(docId: Int, nodeIdsJson: String): String
        fun domParent(docId: Int, nodeIdsJson: String): String
        fun domParents(docId: Int, nodeIdsJson: String, selector: String?): String
        fun domClosest(docId: Int, nodeIdsJson: String, selector: String): String
        fun domNext(docId: Int, nodeIdsJson: String): String
        fun domPrev(docId: Int, nodeIdsJson: String): String
        fun domSiblings(docId: Int, nodeIdsJson: String, selector: String?): String
        fun domFilter(docId: Int, nodeIdsJson: String, selector: String, negate: Boolean): String
        fun domMatches(docId: Int, nodeIdsJson: String, selector: String): Boolean
        fun domHasClass(docId: Int, nodeIdsJson: String, className: String): Boolean
        fun domWalkHtml(html: String): String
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
                var hasUserAgent = false
                headersObj?.keys()?.forEach { k ->
                    val v = headersObj.optString(k)
                    if (k.equals("Content-Type", ignoreCase = true)) contentType = v
                    if (k.equals("User-Agent", ignoreCase = true)) hasUserAgent = true
                    builder.header(k, v)
                }
                if (!hasUserAgent) {
                    builder.header(
                        "User-Agent",
                        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36",
                    )
                }
                val m = method.uppercase().ifBlank { "GET" }
                if (m != "GET" && m != "HEAD") {
                    val reqBody = (body ?: "").toRequestBody(
                        (contentType ?: "application/x-www-form-urlencoded").toMediaTypeOrNull(),
                    )
                    builder.method(m, reqBody)
                }
                host.httpClient.newCall(builder.build()).execute().use { resp ->
                    val respHeaders = JSONObject()
                    for (i in 0 until resp.headers.size) {
                        respHeaders.put(resp.headers.name(i).lowercase(), resp.headers.value(i))
                    }
                    JSONObject().apply {
                        put("ok", resp.isSuccessful)
                        put("status", resp.code)
                        put("statusText", resp.message)
                        put("url", resp.request.url.toString())
                        put("headers", respHeaders)
                        put("body", resp.body?.string().orEmpty())
                    }.toString()
                }
            }.getOrElse { err ->
                JSONObject().apply {
                    put("ok", false)
                    put("status", 0)
                    put("statusText", err.message ?: "Network error")
                    put("url", url)
                    put("headers", JSONObject())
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

        override fun domOuterHtml(docId: Int, nodeIdsJson: String): String =
            resolveNodes(docId, nodeIdsJson).firstOrNull()?.outerHtml().orEmpty()

        override fun domAttr(docId: Int, nodeIdsJson: String, attrName: String): String? {
            val first = resolveNodes(docId, nodeIdsJson).firstOrNull() ?: return null
            return if (first.hasAttr(attrName)) first.attr(attrName) else null
        }

        override fun domSetAttr(docId: Int, nodeIdsJson: String, attrName: String, value: String) {
            resolveNodes(docId, nodeIdsJson).forEach { it.attr(attrName, value) }
        }

        override fun domRemove(docId: Int, nodeIdsJson: String) {
            resolveNodes(docId, nodeIdsJson).forEach { it.remove() }
        }

        override fun domEmpty(docId: Int, nodeIdsJson: String) {
            resolveNodes(docId, nodeIdsJson).forEach { it.empty() }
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

        override fun domParents(docId: Int, nodeIdsJson: String, selector: String?): String {
            val out = LinkedHashSet<Element>()
            resolveNodes(docId, nodeIdsJson).forEach { el ->
                el.parents().forEach { p ->
                    if (selector.isNullOrBlank() || runCatching { p.`is`(selector) }.getOrDefault(false)) {
                        out.add(p)
                    }
                }
            }
            return registerElements(out)
        }

        override fun domClosest(docId: Int, nodeIdsJson: String, selector: String): String {
            val out = LinkedHashSet<Element>()
            resolveNodes(docId, nodeIdsJson).forEach { el ->
                runCatching { el.closest(selector) }.getOrNull()?.let(out::add)
            }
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

        override fun domSiblings(docId: Int, nodeIdsJson: String, selector: String?): String {
            val out = LinkedHashSet<Element>()
            resolveNodes(docId, nodeIdsJson).forEach { el ->
                el.siblingElements().forEach { sib ->
                    if (selector.isNullOrBlank() || runCatching { sib.`is`(selector) }.getOrDefault(false)) {
                        out.add(sib)
                    }
                }
            }
            return registerElements(out)
        }

        override fun domFilter(docId: Int, nodeIdsJson: String, selector: String, negate: Boolean): String {
            val out = LinkedHashSet<Element>()
            resolveNodes(docId, nodeIdsJson).forEach { el ->
                val matches = runCatching { el.`is`(selector) }.getOrDefault(false)
                if (if (negate) !matches else matches) out.add(el)
            }
            return registerElements(out)
        }

        override fun domMatches(docId: Int, nodeIdsJson: String, selector: String): Boolean =
            resolveNodes(docId, nodeIdsJson).any { runCatching { it.`is`(selector) }.getOrDefault(false) }

        override fun domHasClass(docId: Int, nodeIdsJson: String, className: String): Boolean =
            resolveNodes(docId, nodeIdsJson).any { it.hasClass(className) }

        override fun domWalkHtml(html: String): String {
            val events = JSONArray()
            val doc = Jsoup.parse(html)
            NodeTraversor.traverse(
                object : NodeVisitor {
                    override fun head(node: Node, depth: Int) {
                        when (node) {
                            is Document -> Unit
                            is Element -> {
                                val attrs = JSONObject()
                                node.attributes().forEach { a ->
                                    attrs.put(a.key.lowercase(), a.value)
                                }
                                events.put(
                                    JSONArray().apply {
                                        put("o")
                                        put(node.tagName().lowercase())
                                        put(attrs)
                                    },
                                )
                            }
                            is TextNode -> {
                                val text = node.wholeText
                                if (text.isNotEmpty()) {
                                    events.put(
                                        JSONArray().apply {
                                            put("t")
                                            put(text)
                                        },
                                    )
                                }
                            }
                        }
                    }

                    override fun tail(node: Node, depth: Int) {
                        if (node is Element && node !is Document) {
                            events.put(
                                JSONArray().apply {
                                    put("c")
                                    put(node.tagName().lowercase())
                                },
                            )
                        }
                    }
                },
                doc,
            )
            return events.toString()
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
            var __microtasks = [];
            var __flushing = false;
            function __enqueueMicrotask(fn) { __microtasks.push(fn); }
            function __flushMicrotasks() {
                if (__flushing) return;
                __flushing = true;
                try {
                    while (__microtasks.length > 0) {
                        var task = __microtasks.shift();
                        task();
                    }
                } finally {
                    __flushing = false;
                }
            }
            globalThis.queueMicrotask = __enqueueMicrotask;
            globalThis.__flushMicrotasks = __flushMicrotasks;
            globalThis.setTimeout = function(fn) { if (typeof fn === 'function') __enqueueMicrotask(fn); return 0; };
            globalThis.clearTimeout = function() {};

            function __cloneFilters(f) {
                if (!f || typeof f !== 'object') return {};
                try { return JSON.parse(JSON.stringify(f)); } catch (e) { return f; }
            }
            globalThis.__cloneFilters = __cloneFilters;

            function __SyncPromise(executor) {
                this._state = 0;
                this._value = undefined;
                this._handlers = [];
                var self = this;
                function resolve(val) {
                    if (self._state !== 0) return;
                    if (val === self) { reject(new TypeError('Chaining cycle detected')); return; }
                    if (val && (typeof val === 'object' || typeof val === 'function')) {
                        var then;
                        try { then = val.then; } catch (e) { reject(e); return; }
                        if (typeof then === 'function') {
                            var called = false;
                            try {
                                then.call(
                                    val,
                                    function(y) { if (!called) { called = true; resolve(y); } },
                                    function(r) { if (!called) { called = true; reject(r); } }
                                );
                            } catch (e) { if (!called) reject(e); }
                            return;
                        }
                    }
                    self._state = 1;
                    self._value = val;
                    self._scheduleFlush();
                }
                function reject(reason) {
                    if (self._state !== 0) return;
                    self._state = 2;
                    self._value = reason;
                    self._scheduleFlush();
                }
                try { executor(resolve, reject); } catch (e) { reject(e); }
            }
            __SyncPromise.prototype._scheduleFlush = function() {
                var self = this;
                __enqueueMicrotask(function() {
                    var handlers = self._handlers;
                    self._handlers = [];
                    for (var i = 0; i < handlers.length; i++) {
                        var h = handlers[i];
                        var cb = self._state === 1 ? h.onFulfilled : h.onRejected;
                        if (typeof cb !== 'function') {
                            if (self._state === 1) h.resolve(self._value);
                            else h.reject(self._value);
                        } else {
                            try { h.resolve(cb(self._value)); } catch (e) { h.reject(e); }
                        }
                    }
                });
            };
            __SyncPromise.prototype.then = function(onFulfilled, onRejected) {
                var self = this;
                return new __SyncPromise(function(resolve, reject) {
                    self._handlers.push({ onFulfilled: onFulfilled, onRejected: onRejected, resolve: resolve, reject: reject });
                    if (self._state !== 0) self._scheduleFlush();
                });
            };
            __SyncPromise.prototype.catch = function(onRejected) { return this.then(null, onRejected); };
            __SyncPromise.prototype.finally = function(onFinally) {
                return this.then(
                    function(v) { return __SyncPromise.resolve(onFinally()).then(function() { return v; }); },
                    function(r) { return __SyncPromise.resolve(onFinally()).then(function() { throw r; }); }
                );
            };
            __SyncPromise.resolve = function(v) {
                if (v instanceof __SyncPromise) return v;
                return new __SyncPromise(function(resolve) { resolve(v); });
            };
            __SyncPromise.reject = function(r) {
                return new __SyncPromise(function(_, reject) { reject(r); });
            };
            __SyncPromise.all = function(iterable) {
                return new __SyncPromise(function(resolve, reject) {
                    var items = Array.from(iterable || []);
                    if (items.length === 0) { resolve([]); return; }
                    var results = new Array(items.length);
                    var remaining = items.length;
                    items.forEach(function(item, idx) {
                        __SyncPromise.resolve(item).then(function(val) {
                            results[idx] = val;
                            if (--remaining === 0) resolve(results);
                        }, reject);
                    });
                });
            };
            __SyncPromise.allSettled = function(iterable) {
                return new __SyncPromise(function(resolve) {
                    var items = Array.from(iterable || []);
                    if (items.length === 0) { resolve([]); return; }
                    var results = new Array(items.length);
                    var remaining = items.length;
                    items.forEach(function(item, idx) {
                        __SyncPromise.resolve(item).then(
                            function(val) { results[idx] = { status: 'fulfilled', value: val }; if (--remaining === 0) resolve(results); },
                            function(err) { results[idx] = { status: 'rejected', reason: err }; if (--remaining === 0) resolve(results); }
                        );
                    });
                });
            };
            __SyncPromise.race = function(iterable) {
                return new __SyncPromise(function(resolve, reject) {
                    Array.from(iterable || []).forEach(function(item) {
                        __SyncPromise.resolve(item).then(resolve, reject);
                    });
                });
            };
            globalThis.Promise = __SyncPromise;

            var console = {
                log: function() { __kurohaBridge.log(Array.prototype.slice.call(arguments).join(' ')); },
                warn: function() { __kurohaBridge.log(Array.prototype.slice.call(arguments).join(' ')); },
                error: function() { __kurohaBridge.log(Array.prototype.slice.call(arguments).join(' ')); }
            };

            var __B64_CHARS = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/=';
            globalThis.btoa = function(input) {
                var str = String(input);
                var output = '';
                for (var block = 0, charCode, i = 0, map = __B64_CHARS;
                     str.charAt(i | 0) || (map = '=', i % 1);
                     output += map.charAt(63 & block >> 8 - i % 1 * 8)) {
                    charCode = str.charCodeAt(i += 3 / 4);
                    block = block << 8 | charCode;
                }
                return output;
            };
            globalThis.atob = function(input) {
                var str = String(input).replace(/=+$/, '');
                var output = '';
                for (var bc = 0, bs = 0, buffer, i = 0; buffer = str.charAt(i++); ~buffer && (bs = bc % 4 ? bs * 64 + buffer : buffer, bc++ % 4) ? output += String.fromCharCode(255 & bs >> (-2 * bc & 6)) : 0) {
                    buffer = __B64_CHARS.indexOf(buffer);
                }
                return output;
            };

            function TextEncoder() {}
            TextEncoder.prototype.encode = function(str) {
                var s = unescape(encodeURIComponent(String(str || '')));
                var out = new Uint8Array(s.length);
                for (var i = 0; i < s.length; i++) out[i] = s.charCodeAt(i);
                return out;
            };
            function TextDecoder() {}
            TextDecoder.prototype.decode = function(buf) {
                var u8 = buf instanceof Uint8Array ? buf : new Uint8Array(buf || 0);
                var s = '';
                for (var i = 0; i < u8.length; i++) s += String.fromCharCode(u8[i]);
                try { return decodeURIComponent(escape(s)); } catch (e) { return s; }
            };
            globalThis.TextEncoder = TextEncoder;
            globalThis.TextDecoder = TextDecoder;

            function Headers(init) {
                this._map = Object.create(null);
                if (init && typeof init === 'object') {
                    if (init instanceof Headers) {
                        var self = this;
                        init.forEach(function(v, k) { self.set(k, v); });
                    } else {
                        var keys = Object.keys(init);
                        for (var i = 0; i < keys.length; i++) this.set(keys[i], init[keys[i]]);
                    }
                }
            }
            Headers.prototype.set = function(k, v) { this._map[String(k).toLowerCase()] = String(v); };
            Headers.prototype.append = function(k, v) {
                var lk = String(k).toLowerCase();
                this._map[lk] = this._map[lk] ? (this._map[lk] + ', ' + String(v)) : String(v);
            };
            Headers.prototype.get = function(k) {
                var v = this._map[String(k).toLowerCase()];
                return v === undefined ? null : v;
            };
            Headers.prototype.has = function(k) { return String(k).toLowerCase() in this._map; };
            Headers.prototype.delete = function(k) { delete this._map[String(k).toLowerCase()]; };
            Headers.prototype.forEach = function(cb) {
                var keys = Object.keys(this._map);
                for (var i = 0; i < keys.length; i++) cb(this._map[keys[i]], keys[i], this);
            };
            globalThis.Headers = Headers;

            function FormData() { this._entries = []; }
            FormData.prototype.append = function(k, v) { this._entries.push([String(k), String(v)]); };
            FormData.prototype.set = function(k, v) {
                var key = String(k);
                this._entries = this._entries.filter(function(e) { return e[0] !== key; });
                this._entries.push([key, String(v)]);
            };
            FormData.prototype.forEach = function(cb) {
                for (var i = 0; i < this._entries.length; i++) cb(this._entries[i][1], this._entries[i][0], this);
            };
            FormData.prototype.toString = function() {
                return this._entries.map(function(e) {
                    return __kurohaBridge.urlEncode(e[0]) + '=' + __kurohaBridge.urlEncode(e[1]);
                }).join('&');
            };
            globalThis.FormData = FormData;

            function URLSearchParams(init) {
                this._entries = [];
                if (typeof init === 'string') {
                    var s = init.charAt(0) === '?' ? init.slice(1) : init;
                    if (s) {
                        var parts = s.split('&');
                        for (var i = 0; i < parts.length; i++) {
                            var idx = parts[i].indexOf('=');
                            var k = idx >= 0 ? decodeURIComponent(parts[i].slice(0, idx).replace(/\+/g, ' ')) : decodeURIComponent(parts[i]);
                            var v = idx >= 0 ? decodeURIComponent(parts[i].slice(idx + 1).replace(/\+/g, ' ')) : '';
                            this._entries.push([k, v]);
                        }
                    }
                } else if (init && typeof init === 'object') {
                    var keys = Object.keys(init);
                    for (var j = 0; j < keys.length; j++) this._entries.push([keys[j], String(init[keys[j]])]);
                }
            }
            URLSearchParams.prototype.append = function(k, v) { this._entries.push([String(k), String(v)]); };
            URLSearchParams.prototype.set = function(k, v) {
                var key = String(k);
                this._entries = this._entries.filter(function(e) { return e[0] !== key; });
                this._entries.push([key, String(v)]);
            };
            URLSearchParams.prototype.get = function(k) {
                for (var i = 0; i < this._entries.length; i++) {
                    if (this._entries[i][0] === String(k)) return this._entries[i][1];
                }
                return null;
            };
            URLSearchParams.prototype.has = function(k) { return this.get(k) !== null; };
            URLSearchParams.prototype.delete = function(k) {
                this._entries = this._entries.filter(function(e) { return e[0] !== String(k); });
            };
            URLSearchParams.prototype.toString = function() {
                return this._entries.map(function(e) {
                    return __kurohaBridge.urlEncode(e[0]) + '=' + __kurohaBridge.urlEncode(e[1]);
                }).join('&');
            };
            globalThis.URLSearchParams = URLSearchParams;

            function URL(url, base) {
                var full = String(url || '');
                if (base && !/^[a-zA-Z][a-zA-Z0-9+.-]*:/.test(full)) {
                    var b = String(base);
                    var mBase = b.match(/^([a-zA-Z][a-zA-Z0-9+.-]*:\/\/[^/?#]+)/);
                    var origin = mBase ? mBase[1] : '';
                    if (full.indexOf('//') === 0) {
                        var proto = b.match(/^([a-zA-Z][a-zA-Z0-9+.-]*:)/);
                        full = (proto ? proto[1] : 'https:') + full;
                    } else if (full.charAt(0) === '/') {
                        full = origin + full;
                    } else {
                        full = b.replace(/[^/]*$/, '') + full;
                    }
                }
                var m = full.match(/^([a-zA-Z][a-zA-Z0-9+.-]*:)\/\/([^/?#]*)([^?#]*)(\?[^#]*)?(#.*)?$/);
                this.href = full;
                this.protocol = m ? m[1] : 'https:';
                this.host = m ? m[2] : '';
                this.hostname = this.host.split(':')[0];
                this.port = this.host.indexOf(':') >= 0 ? this.host.split(':')[1] : '';
                this.origin = m ? (this.protocol + '//' + this.host) : '';
                this.pathname = (m && m[3]) ? m[3] : '/';
                this.search = (m && m[4]) ? m[4] : '';
                this.hash = (m && m[5]) ? m[5] : '';
                this.searchParams = new URLSearchParams(this.search);
            }
            URL.prototype.toString = function() {
                var qs = this.searchParams.toString();
                return this.origin + this.pathname + (qs ? ('?' + qs) : '') + this.hash;
            };
            globalThis.URL = URL;

            var __DEFAULT_HEADERS = {
                'Connection': 'keep-alive',
                'Accept': '*/*',
                'Accept-Language': '*',
                'Sec-Fetch-Mode': 'cors',
                'Cache-Control': 'max-age=0'
            };

            function __normHeaders(init) {
                var out = {};
                var h = init && init.headers;
                if (h instanceof Headers) {
                    h.forEach(function(v, k) { out[k] = v; });
                } else if (h && typeof h === 'object') {
                    var keys = Object.keys(h);
                    for (var i = 0; i < keys.length; i++) out[keys[i]] = String(h[keys[i]]);
                }
                var dk = Object.keys(__DEFAULT_HEADERS);
                for (var j = 0; j < dk.length; j++) {
                    var exists = Object.keys(out).some(function(x) { return x.toLowerCase() === dk[j].toLowerCase(); });
                    if (!exists) out[dk[j]] = __DEFAULT_HEADERS[dk[j]];
                }
                if (init && init.referrer) {
                    var hasRef = Object.keys(out).some(function(x) { return x.toLowerCase() === 'referer'; });
                    if (!hasRef) {
                        var ref = String(init.referrer);
                        if (init.referrerPolicy === 'origin') {
                            try { ref = new URL(ref).origin + '/'; } catch (e) {}
                        }
                        out['Referer'] = ref;
                    }
                }
                return out;
            }

            function __fetchApi(url, init) {
                init = init || {};
                var method = init.method || 'GET';
                var headers = __normHeaders(init);
                var body = null;
                if (init.body != null) {
                    body = (init.body instanceof FormData || init.body instanceof URLSearchParams)
                        ? init.body.toString()
                        : String(init.body);
                }
                var raw = JSON.parse(__kurohaBridge.httpFetch(String(url), String(method), JSON.stringify(headers), body));
                var respHeaders = raw.headers || {};
                return Promise.resolve({
                    ok: !!raw.ok,
                    status: raw.status || 0,
                    statusText: raw.statusText || '',
                    url: raw.url || String(url),
                    headers: {
                        get: function(k) {
                            var v = respHeaders[String(k || '').toLowerCase()];
                            return v === undefined ? null : v;
                        },
                        has: function(k) { return String(k || '').toLowerCase() in respHeaders; }
                    },
                    text: function() { return Promise.resolve(raw.body || ''); },
                    json: function() {
                        try { return Promise.resolve(JSON.parse(raw.body || 'null')); }
                        catch (e) { return Promise.reject(e); }
                    },
                    arrayBuffer: function() { return Promise.resolve(new TextEncoder().encode(raw.body || '').buffer); }
                });
            }

            function __fetchText(url, init) {
                return __fetchApi(url, init).then(function(r) { return r.ok ? r.text() : ''; }).catch(function() { return ''; });
            }

            var __VOID_ELEMENTS = {
                area: 1, base: 1, basefont: 1, br: 1, col: 1, command: 1, embed: 1,
                frame: 1, hr: 1, img: 1, input: 1, isindex: 1, keygen: 1, link: 1,
                meta: 1, param: 1, source: 1, track: 1, wbr: 1
            };
            function __HtmlParser2(handlers, options) {
                this._handlers = handlers || {};
                this._options = options || {};
                this._buf = '';
                this._paused = false;
                this._events = null;
                this._idx = 0;
                this.startIndex = 0;
                this.endIndex = 0;
            }
            __HtmlParser2.prototype.isVoidElement = function(name) {
                return !this._options.xmlMode && !!__VOID_ELEMENTS[String(name || '').toLowerCase()];
            };
            __HtmlParser2.prototype.pause = function() { this._paused = true; };
            __HtmlParser2.prototype.resume = function() {
                this._paused = false;
                this._drain();
            };
            __HtmlParser2.prototype._drain = function() {
                var events = this._events;
                if (!events) return;
                var h = this._handlers;
                while (!this._paused && this._idx < events.length) {
                    var ev = events[this._idx++];
                    var kind = ev[0];
                    if (kind === 'o') {
                        if (h.onopentagname) h.onopentagname(ev[1]);
                        if (h.onopentag) h.onopentag(ev[1], ev[2] || {});
                    } else if (kind === 't') {
                        if (h.ontext) h.ontext(ev[1]);
                    } else if (kind === 'c') {
                        if (h.onclosetag) h.onclosetag(ev[1], false);
                    }
                }
                if (!this._paused && this._idx >= events.length) {
                    this._events = null;
                    if (h.onend) h.onend();
                }
            };
            __HtmlParser2.prototype.write = function(chunk) { if (chunk != null) this._buf += String(chunk); };
            __HtmlParser2.prototype.end = function(chunk) {
                if (chunk != null) this._buf += String(chunk);
                this._events = JSON.parse(__kurohaBridge.domWalkHtml(this._buf));
                this._idx = 0;
                this._buf = '';
                this._drain();
            };
            __HtmlParser2.prototype.parseComplete = function(html) { this.reset(); this.end(html); };
            __HtmlParser2.prototype.reset = function() {
                this._buf = '';
                this._paused = false;
                this._events = null;
                this._idx = 0;
                this.startIndex = 0;
                this.endIndex = 0;
                if (this._handlers && this._handlers.onreset) this._handlers.onreset();
            };

            function __makeStorage() {
                var db = Object.create(null);
                return {
                    get: function(key, raw) {
                        var item = db[String(key)];
                        if (!item) return undefined;
                        if (item.expires && Date.now() > item.expires) { delete db[String(key)]; return undefined; }
                        return raw ? item : item.value;
                    },
                    set: function(key, value, expires) {
                        db[String(key)] = {
                            created: new Date(),
                            value: value,
                            expires: expires instanceof Date ? expires.getTime() : expires
                        };
                    },
                    delete: function(key) { delete db[String(key)]; },
                    clearAll: function() { db = Object.create(null); },
                    getAllKeys: function() { return Object.keys(db); }
                };
            }
            function __makeLocalStorage() {
                var db = Object.create(null);
                return {
                    get: function(key) { return key === undefined ? db : db[String(key)]; },
                    set: function(key, value) { db[String(key)] = String(value); },
                    delete: function(key) { delete db[String(key)]; },
                    clearAll: function() { db = Object.create(null); }
                };
            }
            var __storageLib = {
                storage: __makeStorage(),
                localStorage: __makeLocalStorage(),
                sessionStorage: __makeLocalStorage()
            };

            var __PluginError = {
                Captcha: 'Captcha error, please open in webview',
                Cloudflare: 'Cloudflare is blocking requests. Try again later.',
                RateLimited: 'Too many requests (429). Please try again later.',
                NotFound: 'Content not found (404), it may have been removed from this source.',
                NovelNotFound: 'Novel not found (404), it may have been removed from this source.',
                ChapterNotFound: 'Chapter not found (404), it may have been removed from this source.',
                AuthRequired: 'Authentication required. Please log in via WebView.',
                EmptyContent: 'No readable content was found.',
                InvalidResponse: 'Invalid response from source.',
                NetworkError: 'Could not reach site, please try to open in webview.'
            };
            var __PLUGIN_ERROR_CODES = Object.keys(__PluginError).map(function(k) { return __PluginError[k]; });
            var __STATUS_TO_CODE = {
                401: __PluginError.AuthRequired,
                403: __PluginError.Cloudflare,
                404: __PluginError.NotFound,
                429: __PluginError.RateLimited,
                503: __PluginError.Cloudflare
            };
            var __CHALLENGE_TITLES = [
                'bot verification', 'you are being redirected...', 'un instant...',
                'one moment...', 'just a moment...', 'redirecting...', 'attention required! | cloudflare'
            ];
            var __APP_STORE_REGEX = /^https?:\/\/(?:play\.google\.com|apps\.apple\.com)(?:[/?#]|$)/i;
            function __getHostnameBase(u) {
                var m = String(u || '').match(/^https?:\/\/([^/?#]+)/i);
                var host = (m ? m[1] : '').toLowerCase().replace(/^www\./, '');
                if (!host) return '';
                var parts = host.split('.');
                if (parts.length > 1) parts.pop();
                return parts.join('.');
            }
            function __createPluginError(code, options) {
                var msg = (options && options.message) ? options.message : String(code || 'PluginError');
                var err = new Error(msg);
                err.name = 'PluginError';
                err.code = code;
                if (options && options.status !== undefined) err.status = options.status;
                if (options && options.url) err.url = options.url;
                return err;
            }
            function __httpError(status, message, url) {
                var code = __STATUS_TO_CODE[status] || __PluginError.NetworkError;
                var fallback = (code === __PluginError.NetworkError && status)
                    ? ('Could not reach site (' + status + '), please try to open in webview.')
                    : code;
                return __createPluginError(code, { status: status, message: message || fallback, url: url });
            }
            function __checkResponse(response, options) {
                if (response && (response.ok || (options && options.search && response.status === 404))) {
                    return response;
                }
                if (response && response.status === 404 && options && options.notFoundCode) {
                    throw __createPluginError(options.notFoundCode, {
                        status: response.status,
                        message: options.message,
                        url: response.url || undefined
                    });
                }
                throw __httpError(response ? response.status : 0, options && options.message, response && response.url ? response.url : undefined);
            }
            function __isChallengeHtml(html, requestUrl, responseUrl) {
                if (responseUrl && __APP_STORE_REGEX.test(responseUrl)) return false;
                if (requestUrl && responseUrl) {
                    var reqHost = __getHostnameBase(requestUrl);
                    var resHost = __getHostnameBase(responseUrl);
                    if (reqHost && resHost && reqHost !== resHost) return true;
                }
                var m = String(html || '').match(/<title[^>]*>([^<]*)<\/title>/i);
                var title = m ? m[1].trim().toLowerCase() : '';
                if (!title) return false;
                return __CHALLENGE_TITLES.indexOf(title) !== -1 || /\bcloudflare\b/i.test(title);
            }
            function __assertNoChallenge(html, requestUrl, responseUrl, message) {
                if (responseUrl && __APP_STORE_REGEX.test(responseUrl)) {
                    throw __createPluginError(__PluginError.InvalidResponse, {
                        message: message || 'Site redirected to an app store; content is unavailable on the web.',
                        url: responseUrl
                    });
                }
                if (__isChallengeHtml(html, requestUrl, responseUrl)) {
                    throw __createPluginError(__PluginError.Captcha, {
                        status: 403,
                        message: message,
                        url: responseUrl || requestUrl
                    });
                }
            }
            function __isPluginError(error) {
                return !!(error && typeof error === 'object' && typeof error.code === 'string' && __PLUGIN_ERROR_CODES.indexOf(error.code) !== -1);
            }
            var __pluginErrorLib = {
                PluginError: __PluginError,
                createPluginError: __createPluginError,
                httpError: __httpError,
                checkResponse: __checkResponse,
                isChallengeHtml: __isChallengeHtml,
                assertNoChallenge: __assertNoChallenge,
                isPluginError: __isPluginError
            };

            function __makeCheerioSelection(docId, ids) {
                var sel = {
                    _docId: docId,
                    _ids: ids,
                    length: ids.length,
                    text: function() { return __kurohaBridge.domText(docId, JSON.stringify(ids)); },
                    html: function() { return __kurohaBridge.domHtml(docId, JSON.stringify(ids)); },
                    attr: function(name, value) {
                        if (arguments.length >= 2) {
                            __kurohaBridge.domSetAttr(docId, JSON.stringify(ids), String(name), String(value));
                            return sel;
                        }
                        return __kurohaBridge.domAttr(docId, JSON.stringify(ids), String(name));
                    },
                    prop: function(name) { return __kurohaBridge.domAttr(docId, JSON.stringify(ids), String(name)); },
                    val: function() { return __kurohaBridge.domAttr(docId, JSON.stringify(ids), 'value') || ''; },
                    data: function(name) { return __kurohaBridge.domAttr(docId, JSON.stringify(ids), 'data-' + String(name)); },
                    find: function(q) {
                        var next = JSON.parse(__kurohaBridge.domSelect(docId, JSON.stringify(ids), String(q)));
                        return __makeCheerioSelection(docId, next);
                    },
                    children: function(q) {
                        var next = JSON.parse(__kurohaBridge.domChildren(docId, JSON.stringify(ids)));
                        var res = __makeCheerioSelection(docId, next);
                        return q ? res.filter(q) : res;
                    },
                    contents: function() {
                        var next = JSON.parse(__kurohaBridge.domChildren(docId, JSON.stringify(ids)));
                        return __makeCheerioSelection(docId, next);
                    },
                    parent: function(q) {
                        var next = JSON.parse(__kurohaBridge.domParent(docId, JSON.stringify(ids)));
                        var res = __makeCheerioSelection(docId, next);
                        return q ? res.filter(q) : res;
                    },
                    parents: function(q) {
                        var next = JSON.parse(__kurohaBridge.domParents(docId, JSON.stringify(ids), q ? String(q) : null));
                        return __makeCheerioSelection(docId, next);
                    },
                    closest: function(q) {
                        var next = JSON.parse(__kurohaBridge.domClosest(docId, JSON.stringify(ids), String(q)));
                        return __makeCheerioSelection(docId, next);
                    },
                    next: function(q) {
                        var next = JSON.parse(__kurohaBridge.domNext(docId, JSON.stringify(ids)));
                        var res = __makeCheerioSelection(docId, next);
                        return q ? res.filter(q) : res;
                    },
                    prev: function(q) {
                        var next = JSON.parse(__kurohaBridge.domPrev(docId, JSON.stringify(ids)));
                        var res = __makeCheerioSelection(docId, next);
                        return q ? res.filter(q) : res;
                    },
                    siblings: function(q) {
                        var next = JSON.parse(__kurohaBridge.domSiblings(docId, JSON.stringify(ids), q ? String(q) : null));
                        return __makeCheerioSelection(docId, next);
                    },
                    filter: function(q) {
                        if (typeof q === 'function') {
                            var out = [];
                            for (var i = 0; i < ids.length; i++) {
                                var el = { _docId: docId, _id: ids[i] };
                                if (q.call(el, i, el)) out.push(ids[i]);
                            }
                            return __makeCheerioSelection(docId, out);
                        }
                        var next = JSON.parse(__kurohaBridge.domFilter(docId, JSON.stringify(ids), String(q), false));
                        return __makeCheerioSelection(docId, next);
                    },
                    not: function(q) {
                        var next = JSON.parse(__kurohaBridge.domFilter(docId, JSON.stringify(ids), String(q), true));
                        return __makeCheerioSelection(docId, next);
                    },
                    is: function(q) { return __kurohaBridge.domMatches(docId, JSON.stringify(ids), String(q)); },
                    hasClass: function(c) { return __kurohaBridge.domHasClass(docId, JSON.stringify(ids), String(c)); },
                    first: function() { return __makeCheerioSelection(docId, ids.length ? [ids[0]] : []); },
                    last: function() { return __makeCheerioSelection(docId, ids.length ? [ids[ids.length - 1]] : []); },
                    eq: function(i) {
                        var idx = i < 0 ? ids.length + i : i;
                        return __makeCheerioSelection(docId, (idx >= 0 && idx < ids.length) ? [ids[idx]] : []);
                    },
                    slice: function(start, end) { return __makeCheerioSelection(docId, ids.slice(start, end)); },
                    clone: function() { return __makeCheerioSelection(docId, ids.slice()); },
                    remove: function() { __kurohaBridge.domRemove(docId, JSON.stringify(ids)); return sel; },
                    empty: function() { __kurohaBridge.domEmpty(docId, JSON.stringify(ids)); return sel; },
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
                    dollar.html = function(el) {
                        if (!el) return __kurohaBridge.domHtml(docId, '[0]');
                        if (el._ids) return __kurohaBridge.domOuterHtml(el._docId || docId, JSON.stringify(el._ids));
                        if (el._id != null) return __kurohaBridge.domOuterHtml(el._docId || docId, JSON.stringify([el._id]));
                        return __kurohaBridge.domHtml(docId, '[0]');
                    };
                    dollar.text = function(el) {
                        if (!el) return __kurohaBridge.domText(docId, '[0]');
                        if (el._ids) return __kurohaBridge.domText(el._docId || docId, JSON.stringify(el._ids));
                        if (el._id != null) return __kurohaBridge.domText(el._docId || docId, JSON.stringify([el._id]));
                        return '';
                    };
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

            var __urlencodeLib = {
                encode: function(s) { return __kurohaBridge.urlEncode(String(s || '')); },
                decode: function(s) {
                    try { return decodeURIComponent(String(s || '').replace(/\+/g, ' ')); }
                    catch (e) { return String(s || ''); }
                }
            };

            var __modules = {
                'cheerio': __cheerioLib,
                'htmlparser2': { Parser: __HtmlParser2 },
                'dayjs': __dayjs,
                'urlencode': __urlencodeLib,
                '@libs/fetch': {
                    fetchApi: __fetchApi,
                    fetchText: __fetchText,
                    fetchFile: __fetchText,
                    fetchProto: function() { return Promise.reject(new Error('fetchProto is not supported')); }
                },
                '@libs/storage': __storageLib,
                '@libs/pluginError': __pluginErrorLib,
                '@libs/novelStatus': {
                    NovelStatus: {
                        Unknown: 'Unknown',
                        Ongoing: 'Ongoing',
                        Completed: 'Completed',
                        Licensed: 'Licensed',
                        PublishingFinished: 'Publishing Finished',
                        Cancelled: 'Cancelled',
                        OnHiatus: 'On Hiatus',
                        STUB: 'STUB',
                        Inactive: 'Inactive'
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
                '@libs/isAbsoluteUrl': {
                    isUrlAbsolute: function(u) {
                        var s = String(u || '');
                        return s.indexOf('//') === 0 || s.indexOf('://') > 0;
                    }
                }
            };

            function require(name) {
                if (__modules[name]) return __modules[name];
                return {};
            }
            globalThis.fetch = __fetchApi;
            globalThis.fetchApi = __fetchApi;
            globalThis.fetchText = __fetchText;
        """.trimIndent()
    }
}
