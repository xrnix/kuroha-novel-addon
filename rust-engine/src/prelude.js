// LNReader v3 Host Prelude (platform-agnostic QuickJS shim).
// Native DOM queries and HTTP requests delegate to Rust `__kurohaBridge`.

if (typeof console === "undefined") {
  globalThis.console = { log: function () {}, warn: function () {}, error: function () {}, debug: function () {} };
}

if (typeof URLSearchParams === "undefined") {
  globalThis.URLSearchParams = function URLSearchParams(init) {
    this._pairs = [];
    if (typeof init === "string") {
      var s = init.charAt(0) === "?" ? init.slice(1) : init;
      if (s) {
        var parts = s.split("&");
        for (var i = 0; i < parts.length; i++) {
          var eq = parts[i].indexOf("=");
          if (eq >= 0) {
            this._pairs.push([
              decodeURIComponent(parts[i].slice(0, eq).replace(/\+/g, " ")),
              decodeURIComponent(parts[i].slice(eq + 1).replace(/\+/g, " "))
            ]);
          } else if (parts[i]) {
            this._pairs.push([decodeURIComponent(parts[i].replace(/\+/g, " ")), ""]);
          }
        }
      }
    } else if (Array.isArray(init)) {
      for (var j = 0; j < init.length; j++) {
        if (init[j] && init[j].length >= 2) this._pairs.push([String(init[j][0]), String(init[j][1])]);
      }
    } else if (init && typeof init === "object") {
      var keys = Object.keys(init);
      for (var k = 0; k < keys.length; k++) {
        this._pairs.push([keys[k], String(init[keys[k]])]);
      }
    }
  };
  URLSearchParams.prototype.append = function (k, v) { this._pairs.push([String(k), String(v)]); };
  URLSearchParams.prototype.set = function (k, v) {
    var key = String(k), val = String(v), replaced = false;
    var next = [];
    for (var i = 0; i < this._pairs.length; i++) {
      if (this._pairs[i][0] === key) {
        if (!replaced) { next.push([key, val]); replaced = true; }
      } else {
        next.push(this._pairs[i]);
      }
    }
    if (!replaced) next.push([key, val]);
    this._pairs = next;
  };
  URLSearchParams.prototype.get = function (k) {
    var key = String(k);
    for (var i = 0; i < this._pairs.length; i++) if (this._pairs[i][0] === key) return this._pairs[i][1];
    return null;
  };
  URLSearchParams.prototype.getAll = function (k) {
    var key = String(k), out = [];
    for (var i = 0; i < this._pairs.length; i++) if (this._pairs[i][0] === key) out.push(this._pairs[i][1]);
    return out;
  };
  URLSearchParams.prototype.has = function (k) { return this.get(k) !== null; };
  URLSearchParams.prototype.delete = function (k) {
    var key = String(k);
    this._pairs = this._pairs.filter(function (p) { return p[0] !== key; });
  };
  URLSearchParams.prototype.forEach = function (cb) {
    for (var i = 0; i < this._pairs.length; i++) cb(this._pairs[i][1], this._pairs[i][0], this);
  };
  URLSearchParams.prototype.toString = function () {
    return this._pairs.map(function (p) {
      return encodeURIComponent(p[0]) + "=" + encodeURIComponent(p[1]);
    }).join("&");
  };
}

if (typeof URL === "undefined") {
  globalThis.URL = function URL(input, base) {
    var raw = String(input || "");
    if (base && !/^[a-zA-Z][a-zA-Z0-9+.-]*:\/\//.test(raw)) {
      var b = String(base);
      var mBase = b.match(/^([a-zA-Z][a-zA-Z0-9+.-]*:\/\/[^\/?#]+)/);
      if (raw.charAt(0) === "/") {
        raw = (mBase ? mBase[1] : b.replace(/\/+$/, "")) + raw;
      } else {
        raw = b.replace(/\/[^\/]*$/, "/") + raw;
      }
    }
    var m = raw.match(/^([a-zA-Z][a-zA-Z0-9+.-]*:)\/\/([^\/?#]+)([^?#]*)(\?[^#]*)?(#.*)?$/);
    this.protocol = m ? m[1] : "https:";
    this.host = m ? m[2] : "";
    this.hostname = this.host.split(":")[0];
    this.port = this.host.indexOf(":") >= 0 ? this.host.split(":")[1] : "";
    this.origin = this.protocol + "//" + this.host;
    this.pathname = m && m[3] ? m[3] : "/";
    this.search = m && m[4] ? m[4] : "";
    this.hash = m && m[5] ? m[5] : "";
    this.searchParams = new URLSearchParams(this.search);
    Object.defineProperty(this, "href", {
      get: function () {
        var qs = this.searchParams.toString();
        return this.origin + this.pathname + (qs ? "?" + qs : "") + this.hash;
      }
    });
  };
  URL.prototype.toString = function () { return this.href; };
}

if (typeof FormData === "undefined") {
  globalThis.FormData = function FormData() { this._pairs = []; };
  FormData.prototype.append = function (k, v) { this._pairs.push([String(k), String(v)]); };
  FormData.prototype.toString = function () {
    return this._pairs.map(function (p) { return encodeURIComponent(p[0]) + "=" + encodeURIComponent(p[1]); }).join("&");
  };
}

function __cloneFilters(filters) {
  if (!filters || typeof filters !== "object") return {};
  var out = {};
  for (var k in filters) {
    if (!Object.prototype.hasOwnProperty.call(filters, k)) continue;
    var f = filters[k];
    out[k] = f && typeof f === "object" ? Object.assign({}, f) : f;
  }
  return out;
}

function __fetchApi(url, init) {
  var opts = init && typeof init === "object" ? init : {};
  var method = String(opts.method || "GET").toUpperCase();
  var headers = opts.headers && typeof opts.headers === "object" ? opts.headers : {};
  var body = opts.body != null ? String(opts.body) : "";
  try {
    var raw = __kuroha_http_fetch(String(url || ""), method, JSON.stringify(headers), body);
    var parsed = JSON.parse(raw);
    var resText = String(parsed.body || "");
    var status = Number(parsed.status || 200);
    var ok = status >= 200 && status < 300;
    var resHeaders = parsed.headers || {};
    return Promise.resolve({
      ok: ok,
      status: status,
      url: String(parsed.url || url || ""),
      headers: {
        get: function (k) {
          var lk = String(k || "").toLowerCase();
          return resHeaders[lk] || resHeaders[k] || null;
        },
      },
      text: function () {
        return Promise.resolve(resText);
      },
      json: function () {
        try {
          return Promise.resolve(JSON.parse(resText));
        } catch (e) {
          return Promise.reject(e);
        }
      },
    });
  } catch (err) {
    return Promise.reject(err);
  }
}

function __fetchText(url, init) {
  return __fetchApi(url, init).then(function (r) {
    return r.text();
  });
}

function __makeCheerioSelection(docId, ids) {
  ids = Array.isArray(ids) ? ids : [];
  var sel = {
    _docId: docId,
    _ids: ids,
    length: ids.length,
    find: function (selector) {
      var next = JSON.parse(__kuroha_dom_select(docId, JSON.stringify(ids), String(selector || "*")));
      return __makeCheerioSelection(docId, next);
    },
    children: function (selector) {
      var next = JSON.parse(__kuroha_dom_children(docId, JSON.stringify(ids), String(selector || "")));
      return __makeCheerioSelection(docId, next);
    },
    first: function () {
      return __makeCheerioSelection(docId, ids.length ? [ids[0]] : []);
    },
    last: function () {
      return __makeCheerioSelection(docId, ids.length ? [ids[ids.length - 1]] : []);
    },
    eq: function (i) {
      var idx = i < 0 ? ids.length + i : i;
      return __makeCheerioSelection(docId, ids[idx] != null ? [ids[idx]] : []);
    },
    text: function () {
      return __kuroha_dom_text(docId, JSON.stringify(ids));
    },
    html: function () {
      return __kuroha_dom_html(docId, JSON.stringify(ids));
    },
    attr: function (name) {
      var v = __kuroha_dom_attr(docId, JSON.stringify(ids), String(name || ""));
      return v === "__KUROHA_NULL__" ? undefined : v;
    },
    remove: function () {
      __kuroha_dom_remove(docId, JSON.stringify(ids));
      return sel;
    },
    each: function (cb) {
      for (var i = 0; i < ids.length; i++) {
        var el = { _docId: docId, _id: ids[i] };
        if (cb.call(el, i, el) === false) break;
      }
      return sel;
    },
    map: function (cb) {
      var out = [];
      for (var i = 0; i < ids.length; i++) {
        var el = { _docId: docId, _id: ids[i] };
        var v = cb.call(el, i, el);
        if (v != null) out.push(v);
      }
      return {
        get: function () {
          return out;
        },
        toArray: function () {
          return out;
        },
      };
    },
    toArray: function () {
      return ids.map(function (id) {
        return { _docId: docId, _id: id };
      });
    },
    get: function (i) {
      if (i == null) return sel.toArray();
      return ids[i] != null ? { _docId: docId, _id: ids[i] } : undefined;
    },
  };
  return sel;
}

var __cheerioLib = {
  load: function (html) {
    var docId = __kuroha_dom_load(String(html || ""));
    var dollar = function (selector, context) {
      if (selector && typeof selector === "object") {
        if (selector._ids) return selector;
        if (selector._id != null) return __makeCheerioSelection(selector._docId || docId, [selector._id]);
      }
      var rootIds = context && context._ids ? context._ids : [0];
      var ids = JSON.parse(__kuroha_dom_select(docId, JSON.stringify(rootIds), String(selector || "*")));
      return __makeCheerioSelection(docId, ids);
    };
    dollar.html = function (el) {
      if (!el) return __kuroha_dom_html(docId, "[0]");
      if (el._ids) return __kuroha_dom_outer_html(el._docId || docId, JSON.stringify(el._ids));
      if (el._id != null) return __kuroha_dom_outer_html(el._docId || docId, JSON.stringify([el._id]));
      return __kuroha_dom_html(docId, "[0]");
    };
    dollar.text = function (el) {
      if (!el) return __kuroha_dom_text(docId, "[0]");
      if (el._ids) return __kuroha_dom_text(el._docId || docId, JSON.stringify(el._ids));
      if (el._id != null) return __kuroha_dom_text(el._docId || docId, JSON.stringify([el._id]));
      return "";
    };
    dollar.root = function () {
      return __makeCheerioSelection(docId, [0]);
    };
    return dollar;
  },
};

var __dayjs = function (input) {
  var d = input ? new Date(input) : new Date();
  return {
    format: function () {
      return isNaN(d.getTime()) ? "" : d.toISOString().slice(0, 10);
    },
    toISOString: function () {
      return isNaN(d.getTime()) ? "" : d.toISOString();
    },
    subtract: function (n, unit) {
      var ms = 0;
      var u = String(unit || "").toLowerCase();
      if (u.indexOf("day") === 0) ms = n * 86400000;
      else if (u.indexOf("hour") === 0) ms = n * 3600000;
      else if (u.indexOf("min") === 0) ms = n * 60000;
      else if (u.indexOf("week") === 0) ms = n * 604800000;
      else if (u.indexOf("month") === 0) ms = n * 2592000000;
      else if (u.indexOf("year") === 0) ms = n * 31536000000;
      return __dayjs(new Date(d.getTime() - ms));
    },
    valueOf: function () {
      return d.getTime();
    },
  };
};
__dayjs.extend = function () {};

var __urlencodeLib = {
  encode: function (s) {
    return encodeURIComponent(String(s || ""));
  },
  decode: function (s) {
    try {
      return decodeURIComponent(String(s || "").replace(/\+/g, " "));
    } catch (e) {
      return String(s || "");
    }
  },
};

var __storageMap = {};
var __storageLib = {
  storage: {
    get: function (k) {
      return __storageMap[k];
    },
    set: function (k, v) {
      __storageMap[k] = v;
    },
    delete: function (k) {
      delete __storageMap[k];
    },
    clearAll: function () {
      __storageMap = {};
    },
  },
};

var __VOID_ELEMENTS = {
  area: 1, base: 1, basefont: 1, br: 1, col: 1, command: 1, embed: 1,
  frame: 1, hr: 1, img: 1, input: 1, isindex: 1, keygen: 1, link: 1,
  meta: 1, param: 1, source: 1, track: 1, wbr: 1
};
function __HtmlParser2(handlers, options) {
  this._handlers = handlers || {};
  this._options = options || {};
  this._buf = "";
  this._paused = false;
  this._events = null;
  this._idx = 0;
  this.startIndex = 0;
  this.endIndex = 0;
}
__HtmlParser2.prototype.isVoidElement = function (name) {
  return !this._options.xmlMode && !!__VOID_ELEMENTS[String(name || "").toLowerCase()];
};
__HtmlParser2.prototype.pause = function () { this._paused = true; };
__HtmlParser2.prototype.resume = function () {
  this._paused = false;
  this._drain();
};
__HtmlParser2.prototype._drain = function () {
  var events = this._events;
  if (!events) return;
  var h = this._handlers;
  while (!this._paused && this._idx < events.length) {
    var ev = events[this._idx++];
    var kind = ev[0];
    if (kind === "o") {
      if (h.onopentagname) h.onopentagname(ev[1]);
      if (h.onopentag) h.onopentag(ev[1], ev[2] || {});
    } else if (kind === "t") {
      if (h.ontext) h.ontext(ev[1]);
    } else if (kind === "c") {
      if (h.onclosetag) h.onclosetag(ev[1], false);
    }
  }
  if (!this._paused && this._idx >= events.length) {
    this._events = null;
    if (h.onend) h.onend();
  }
};
__HtmlParser2.prototype.write = function (chunk) { if (chunk != null) this._buf += String(chunk); };
__HtmlParser2.prototype.end = function (chunk) {
  if (chunk != null) this._buf += String(chunk);
  this._events = JSON.parse(__kuroha_dom_walk_html(this._buf));
  this._idx = 0;
  this._buf = "";
  this._drain();
};
__HtmlParser2.prototype.parseComplete = function (html) { this.reset(); this.end(html); };
__HtmlParser2.prototype.reset = function () {
  this._buf = "";
  this._paused = false;
  this._events = null;
  this._idx = 0;
  this.startIndex = 0;
  this.endIndex = 0;
  if (this._handlers && this._handlers.onreset) this._handlers.onreset();
};

var __modules = {
  cheerio: __cheerioLib,
  htmlparser2: { Parser: __HtmlParser2 },
  dayjs: __dayjs,
  urlencode: __urlencodeLib,
  "@libs/fetch": {
    fetchApi: __fetchApi,
    fetchText: __fetchText,
    fetchFile: __fetchText,
    fetchProto: function () {
      return Promise.reject(new Error("fetchProto is not supported"));
    },
  },
  "@libs/storage": __storageLib,
  "@libs/pluginError": (function () {
    var PluginErrorEnum = {
      NotFound: "NOT_FOUND",
      NovelNotFound: "NOVEL_NOT_FOUND",
      ChapterNotFound: "CHAPTER_NOT_FOUND",
      Captcha: "CAPTCHA",
      Cloudflare: "CLOUDFLARE",
      RateLimited: "RATE_LIMITED",
      LoginRequired: "LOGIN_REQUIRED",
      NetworkError: "NETWORK_ERROR",
      InvalidResponse: "INVALID_RESPONSE",
      ParseError: "PARSE_ERROR",
      Unknown: "UNKNOWN",
      NOT_FOUND: "NOT_FOUND",
      CLOUDFLARE: "CLOUDFLARE",
      RATE_LIMITED: "RATE_LIMITED",
      LOGIN_REQUIRED: "LOGIN_REQUIRED",
      NETWORK_ERROR: "NETWORK_ERROR",
      PARSE_ERROR: "PARSE_ERROR",
      UNKNOWN: "UNKNOWN",
    };
    var STATUS_TO_CODE = {
      401: PluginErrorEnum.LoginRequired,
      403: PluginErrorEnum.Captcha,
      404: PluginErrorEnum.NotFound,
      429: PluginErrorEnum.RateLimited,
      503: PluginErrorEnum.Captcha,
    };
    var CHALLENGE_TITLES = [
      "just a moment...",
      "attention required! | cloudflare",
      "please wait... | cloudflare",
      "checking your browser",
      "ddos-guard",
      "access denied",
    ];
    var APP_STORE_REGEX = /(?:play\.google\.com\/store|apps\.apple\.com\/)/i;
    function getHostnameBase(u) {
      var m = String(u || "").match(/^https?:\/\/([^\/:?#]+)/i);
      if (!m) return "";
      var parts = m[1].toLowerCase().split(".");
      return parts.length >= 2 ? parts.slice(-2).join(".") : m[1].toLowerCase();
    }
    function createPluginError(code, details) {
      var d = details && typeof details === "object" ? details : {};
      var msg = d.message || String(code || "PluginError");
      var err = new Error(msg);
      err.code = code || PluginErrorEnum.Unknown;
      err.details = d;
      return err;
    }
    function httpError(status, message, url) {
      var code = STATUS_TO_CODE[status] || PluginErrorEnum.NetworkError;
      var fallback = message || ("HTTP error " + status + " (" + code + ")");
      return createPluginError(code, { status: status, message: fallback, url: url });
    }
    function checkResponse(res, opts) {
      if (res && (res.ok || (opts && opts.search && res.status === 404))) {
        return res;
      }
      if (res && res.status === 404 && opts && opts.notFoundCode) {
        throw createPluginError(opts.notFoundCode, {
          status: res.status,
          message: opts.message,
          url: res.url || undefined,
        });
      }
      throw httpError(res ? res.status : 0, opts && opts.message, res && res.url ? res.url : undefined);
    }
    function checkStatus(res) {
      if (!res || (!res.ok && res.status >= 400)) {
        throw httpError(res ? res.status : 0, null, res && res.url ? res.url : undefined);
      }
      return res;
    }
    function isChallengeHtml(html, requestUrl, responseUrl) {
      if (responseUrl && APP_STORE_REGEX.test(responseUrl)) return false;
      if (requestUrl && responseUrl) {
        var reqHost = getHostnameBase(requestUrl);
        var resHost = getHostnameBase(responseUrl);
        if (reqHost && resHost && reqHost !== resHost) return true;
      }
      var m = String(html || "").match(/<title[^>]*>([^<]*)<\/title>/i);
      var title = m ? m[1].trim().toLowerCase() : "";
      if (!title) return false;
      return CHALLENGE_TITLES.indexOf(title) !== -1 || /\bcloudflare\b/i.test(title);
    }
    function assertNoChallenge(html, requestUrl, responseUrl, message) {
      if (responseUrl && APP_STORE_REGEX.test(responseUrl)) {
        throw createPluginError(PluginErrorEnum.InvalidResponse, {
          message: message || "Site redirected to an app store; content is unavailable on the web.",
          url: responseUrl,
        });
      }
      if (isChallengeHtml(html, requestUrl, responseUrl)) {
        throw createPluginError(PluginErrorEnum.Captcha, {
          status: 403,
          message: message || "Cloudflare challenge detected",
          url: responseUrl || requestUrl,
        });
      }
    }
    function isPluginError(err) {
      return !!(err && typeof err === "object" && typeof err.code === "string");
    }
    return {
      PluginError: PluginErrorEnum,
      PluginErrorCode: PluginErrorEnum,
      createPluginError: createPluginError,
      httpError: httpError,
      checkResponse: checkResponse,
      checkStatus: checkStatus,
      isChallengeHtml: isChallengeHtml,
      assertNoChallenge: assertNoChallenge,
      isPluginError: isPluginError,
    };
  })(),
  "@libs/novelStatus": {
    NovelStatus: {
      Unknown: "Unknown",
      Ongoing: "Ongoing",
      Completed: "Completed",
      Licensed: "Licensed",
      PublishingFinished: "Publishing Finished",
      Cancelled: "Cancelled",
      OnHiatus: "On Hiatus",
      STUB: "STUB",
      Inactive: "Inactive",
    },
  },
  "@libs/filterInputs": {
    FilterTypes: {
      TextInput: "Text",
      Picker: "Picker",
      CheckboxGroup: "Checkbox",
      ExcludableCheckboxGroup: "XCheckbox",
      Switch: "Switch",
    },
  },
  "@libs/defaultCover": { defaultCover: "" },
  "@libs/isAbsoluteUrl": {
    isUrlAbsolute: function (u) {
      var s = String(u || "");
      return s.indexOf("//") === 0 || s.indexOf("://") > 0;
    },
  },
};

function require(name) {
  if (__modules[name]) return __modules[name];
  return {};
}

globalThis.fetch = __fetchApi;
globalThis.fetchApi = __fetchApi;
globalThis.fetchText = __fetchText;
globalThis.require = require;
globalThis.__cloneFilters = __cloneFilters;
