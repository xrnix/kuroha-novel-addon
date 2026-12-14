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

    fun evict(pluginId: String) {
        // Stateless per-call QuickJS instances keep memory low and avoid cross-plugin leaks.
    }

    fun close() = Unit

    suspend fun getPopular(pluginId: String, page: Int): List<NovelItem> {
        val json = invokePlugin(
            pluginId = pluginId,
            callJs = "plugin.popularNovels($page, { showLatestNovels: false, filters: plugin.filters || {} })",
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
        fun domAttr(docId: Int, nodeIdsJson: String, attrName: String): String?
        fun domRemove(docId: Int, nodeIdsJson: String)
        fun domChildren(docId: Int, nodeIdsJson: String): String
        fun domParent(docId: Int, nodeIdsJson: String): String
        fun domNext(docId: Int, nodeIdsJson: String): String
        fun domPrev(docId: Int, nodeIdsJson: String): String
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
            function __enqueueMicrotask(fn) {
                __microtasks.push(fn);
            }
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

            function __SyncPromise(executor) {
                this._state = 0; // 0=pending, 1=fulfilled, 2=rejected
                this._value = undefined;
                this._handlers = [];
                var self = this;
                function resolve(val) {
                    if (self._state !== 0) return;
                    if (val === self) {
                        reject(new TypeError('Chaining cycle detected for promise'));
                        return;
                    }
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
                            } catch (e) {
                                if (!called) reject(e);
                            }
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
                try {
                    executor(resolve, reject);
                } catch (e) {
                    reject(e);
                }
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
                            try {
                                h.resolve(cb(self._value));
                            } catch (e) {
                                h.reject(e);
                            }
                        }
                    }
                });
            };
            __SyncPromise.prototype.then = function(onFulfilled, onRejected) {
                var self = this;
                return new __SyncPromise(function(resolve, reject) {
                    self._handlers.push({
                        onFulfilled: onFulfilled,
                        onRejected: onRejected,
                        resolve: resolve,
                        reject: reject
                    });
                    if (self._state !== 0) {
                        self._scheduleFlush();
                    }
                });
            };
            __SyncPromise.prototype.catch = function(onRejected) {
                return this.then(null, onRejected);
            };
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
                            remaining--;
                            if (remaining === 0) resolve(results);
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
                            function(val) {
                                results[idx] = { status: 'fulfilled', value: val };
                                if (--remaining === 0) resolve(results);
                            },
                            function(err) {
                                results[idx] = { status: 'rejected', reason: err };
                                if (--remaining === 0) resolve(results);
                            }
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

            function FormData() {
                this._entries = [];
            }
            FormData.prototype.append = function(k, v) {
                this._entries.push([String(k), String(v)]);
            };
            FormData.prototype.set = function(k, v) {
                var key = String(k);
                this._entries = this._entries.filter(function(e) { return e[0] !== key; });
                this._entries.push([key, String(v)]);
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
                    for (var j = 0; j < keys.length; j++) {
                        this._entries.push([keys[j], String(init[keys[j]])]);
                    }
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
            URLSearchParams.prototype.toString = function() {
                return this._entries.map(function(e) {
                    return __kurohaBridge.urlEncode(e[0]) + '=' + __kurohaBridge.urlEncode(e[1]);
                }).join('&');
            };
            globalThis.URLSearchParams = URLSearchParams;

            function __fetchApi(url, init) {
                init = init || {};
                var method = init.method || 'GET';
                var headers = init.headers || {};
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
                    url: raw.url || url,
                    headers: {
                        get: function(k) { return respHeaders[String(k || '').toLowerCase()] || null; },
                        has: function(k) { return String(k || '').toLowerCase() in respHeaders; }
                    },
                    text: function() { return Promise.resolve(raw.body || ''); },
                    json: function() { return Promise.resolve(JSON.parse(raw.body || '{}')); }
                });
            }

            function __fetchText(url, init) {
                return __fetchApi(url, init).then(function(r) { return r.text(); });
            }

            function __HtmlParser2(handlers) {
                this._handlers = handlers || {};
                this._buf = '';
            }
            __HtmlParser2.prototype.write = function(chunk) {
                if (chunk != null) this._buf += String(chunk);
            };
            __HtmlParser2.prototype.end = function(chunk) {
                if (chunk != null) this._buf += String(chunk);
                var events = JSON.parse(__kurohaBridge.domWalkHtml(this._buf));
                this._buf = '';
                var h = this._handlers;
                for (var i = 0; i < events.length; i++) {
                    var ev = events[i];
                    var kind = ev[0];
                    if (kind === 'o') {
                        if (h.onopentagname) h.onopentagname(ev[1]);
                        if (h.onopentag) h.onopentag(ev[1], ev[2] || {});
                    } else if (kind === 't') {
                        if (h.ontext) h.ontext(ev[1]);
                    } else if (kind === 'c') {
                        if (h.onclosetag) h.onclosetag(ev[1]);
                    }
                }
                if (h.onend) h.onend();
            };
            __HtmlParser2.prototype.parseComplete = function(html) {
                this._buf = '';
                this.end(html);
            };
            __HtmlParser2.prototype.reset = function() {
                this._buf = '';
            };

            function __makeStorage() {
                var map = Object.create(null);
                return {
                    get: function(k) { return map[String(k)]; },
                    set: function(k, v) { map[String(k)] = v; },
                    delete: function(k) { delete map[String(k)]; },
                    clearAll: function() { map = Object.create(null); },
                    getAllKeys: function() { return Object.keys(map); }
                };
            }
            var __storageLib = {
                storage: __makeStorage(),
                localStorage: __makeStorage(),
                sessionStorage: __makeStorage()
            };

            var __PluginErrorEnum = {
                NetworkError: 'NetworkError',
                TimeoutError: 'TimeoutError',
                CloudflareError: 'CloudflareError',
                RateLimitError: 'RateLimitError',
                ParseError: 'ParseError',
                NotFoundError: 'NotFoundError',
                AuthError: 'AuthError',
                UnknownError: 'UnknownError'
            };
            function __createPluginError(type, details) {
                var detailStr = '';
                if (typeof details === 'string') detailStr = details;
                else if (details && typeof details === 'object') {
                    detailStr = details.message || details.url || JSON.stringify(details);
                }
                var msg = detailStr ? (String(type || 'PluginError') + ': ' + detailStr) : String(type || 'PluginError');
                var err = new Error(msg);
                err.name = 'PluginError';
                err.type = type;
                err.details = details;
                return err;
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
                'htmlparser2': { Parser: __HtmlParser2 },
                'dayjs': __dayjs,
                'urlencode': { encode: function(s) { return __kurohaBridge.urlEncode(String(s || '')); } },
                '@libs/fetch': { fetchApi: __fetchApi, fetchText: __fetchText, fetchFile: __fetchText, fetchProto: __fetchApi },
                '@libs/storage': __storageLib,
                '@libs/pluginError': { PluginError: __PluginErrorEnum, createPluginError: __createPluginError },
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
            globalThis.fetch = __fetchApi;
            globalThis.fetchApi = __fetchApi;
            globalThis.fetchText = __fetchText;
        """.trimIndent()
    }
}
