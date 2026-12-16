use crate::models::{NovelChapterItem, NovelDetails, NovelItem};
use crate::plugin_store::PluginStore;
use rquickjs::{Context, Function, Runtime};
use scraper::{ElementRef, Html, Selector};
use std::collections::{HashMap, HashSet};
use std::sync::{Arc, Mutex};

const PRELUDE_JS: &str = include_str!("prelude.js");

struct DomDoc {
    html: Html,
    removed: HashSet<usize>,
}

struct DomStore {
    next_id: i32,
    docs: HashMap<i32, DomDoc>,
}

impl DomStore {
    fn new() -> Self {
        Self {
            next_id: 1,
            docs: HashMap::new(),
        }
    }

    fn load(&mut self, html: String) -> i32 {
        let id = self.next_id;
        self.next_id += 1;
        self.docs.insert(
            id,
            DomDoc {
                html: Html::parse_document(&html),
                removed: HashSet::new(),
            },
        );
        id
    }

    fn node_list<'a>(doc: &'a DomDoc) -> Vec<ElementRef<'a>> {
        let mut list = Vec::new();
        for node in doc.html.tree.nodes() {
            if let Some(el) = ElementRef::wrap(node) {
                list.push(el);
            }
        }
        list
    }

    fn is_removed(doc: &DomDoc, el: ElementRef<'_>, index_map: &HashMap<usize, usize>) -> bool {
        let mut cur = Some(el);
        while let Some(e) = cur {
            let raw_id = format!("{:?}", e.id());
            let _ = raw_id;
            if let Some(&idx) = index_map.get(&(e.value() as *const _ as usize)) {
                if doc.removed.contains(&idx) {
                    return true;
                }
            }
            cur = e.parent().and_then(ElementRef::wrap);
        }
        false
    }

    fn select(&self, doc_id: i32, root_ids: &[usize], selector_str: &str) -> Vec<usize> {
        let Some(doc) = self.docs.get(&doc_id) else {
            return Vec::new();
        };
        let Ok(sel) = Selector::parse(selector_str) else {
            return Vec::new();
        };
        let nodes = Self::node_list(doc);
        let ptr_to_idx: HashMap<usize, usize> = nodes
            .iter()
            .enumerate()
            .map(|(i, e)| (e.value() as *const _ as usize, i))
            .collect();

        let mut out = Vec::new();
        let mut seen = HashSet::new();
        let roots: Vec<usize> = if root_ids.is_empty() {
            vec![0]
        } else {
            root_ids.to_vec()
        };

        for r in roots {
            let Some(&root_el) = nodes.get(r) else {
                continue;
            };
            for matched in root_el.select(&sel) {
                if Self::is_removed(doc, matched, &ptr_to_idx) {
                    continue;
                }
                if let Some(&idx) = ptr_to_idx.get(&(matched.value() as *const _ as usize)) {
                    if seen.insert(idx) {
                        out.push(idx);
                    }
                }
            }
        }
        out
    }

    fn children(&self, doc_id: i32, root_ids: &[usize], selector_str: &str) -> Vec<usize> {
        let Some(doc) = self.docs.get(&doc_id) else {
            return Vec::new();
        };
        let sel = if selector_str.trim().is_empty() {
            None
        } else {
            Selector::parse(selector_str).ok()
        };
        let nodes = Self::node_list(doc);
        let ptr_to_idx: HashMap<usize, usize> = nodes
            .iter()
            .enumerate()
            .map(|(i, e)| (e.value() as *const _ as usize, i))
            .collect();

        let mut out = Vec::new();
        let mut seen = HashSet::new();
        for &r in root_ids {
            let Some(&root_el) = nodes.get(r) else {
                continue;
            };
            for child in root_el.children().filter_map(ElementRef::wrap) {
                if Self::is_removed(doc, child, &ptr_to_idx) {
                    continue;
                }
                if let Some(ref s) = sel {
                    if !s.matches(&child) {
                        continue;
                    }
                }
                if let Some(&idx) = ptr_to_idx.get(&(child.value() as *const _ as usize)) {
                    if seen.insert(idx) {
                        out.push(idx);
                    }
                }
            }
        }
        out
    }

    fn text(&self, doc_id: i32, ids: &[usize]) -> String {
        let Some(doc) = self.docs.get(&doc_id) else {
            return String::new();
        };
        let nodes = Self::node_list(doc);
        let ptr_to_idx: HashMap<usize, usize> = nodes
            .iter()
            .enumerate()
            .map(|(i, e)| (e.value() as *const _ as usize, i))
            .collect();
        let mut buf = String::new();
        for &id in ids {
            if let Some(&el) = nodes.get(id) {
                if !Self::is_removed(doc, el, &ptr_to_idx) {
                    for t in el.text() {
                        buf.push_str(t);
                    }
                }
            }
        }
        buf
    }

    fn html(&self, doc_id: i32, ids: &[usize], outer: bool) -> String {
        let Some(doc) = self.docs.get(&doc_id) else {
            return String::new();
        };
        let nodes = Self::node_list(doc);
        let Some(&id) = ids.first() else {
            return String::new();
        };
        let Some(&el) = nodes.get(id) else {
            return String::new();
        };
        if outer {
            el.html()
        } else {
            el.inner_html()
        }
    }

    fn attr(&self, doc_id: i32, ids: &[usize], name: &str) -> String {
        let Some(doc) = self.docs.get(&doc_id) else {
            return "__KUROHA_NULL__".into();
        };
        let nodes = Self::node_list(doc);
        let Some(&id) = ids.first() else {
            return "__KUROHA_NULL__".into();
        };
        nodes
            .get(id)
            .and_then(|el| el.value().attr(name))
            .map(|s| s.to_string())
            .unwrap_or_else(|| "__KUROHA_NULL__".into())
    }

    fn remove(&mut self, doc_id: i32, ids: &[usize]) {
        if let Some(doc) = self.docs.get_mut(&doc_id) {
            for &id in ids {
                doc.removed.insert(id);
            }
        }
    }
}

/// Walk an HTML string using `scraper`'s html5ever parser and emit `htmlparser2`-compatible
/// SAX events as JSON: `["o", tag, attrs]`, `["t", text]`, `["c", tag]`.
fn walk_html_events(html: &str) -> String {
    use scraper::Node;
    let doc = Html::parse_document(html);
    let mut events: Vec<serde_json::Value> = Vec::new();
    let mut stack = vec![(doc.tree.root(), false)];

    while let Some((node, closing)) = stack.pop() {
        match node.value() {
            Node::Document | Node::Fragment => {
                if !closing {
                    let children: Vec<_> = node.children().collect();
                    for child in children.into_iter().rev() {
                        stack.push((child, false));
                    }
                }
            }
            Node::Element(el) => {
                let tag = el.name().to_ascii_lowercase();
                if closing {
                    events.push(serde_json::json!(["c", tag]));
                } else {
                    let mut attrs = serde_json::Map::new();
                    for (k, v) in el.attrs() {
                        attrs.insert(
                            k.to_ascii_lowercase(),
                            serde_json::Value::String(v.to_string()),
                        );
                    }
                    events.push(serde_json::json!(["o", tag, attrs]));
                    stack.push((node, true));
                    let children: Vec<_> = node.children().collect();
                    for child in children.into_iter().rev() {
                        stack.push((child, false));
                    }
                }
            }
            Node::Text(t) => {
                let s: &str = t.as_ref();
                if !s.is_empty() {
                    events.push(serde_json::json!(["t", s]));
                }
            }
            _ => {}
        }
    }

    serde_json::to_string(&events).unwrap_or_else(|_| "[]".into())
}

const DEFAULT_USER_AGENT: &str = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

fn default_browser_headers(url: &str, custom: &HashMap<String, String>) -> Vec<(String, String)> {
    let has = |name: &str| custom.keys().any(|k| k.eq_ignore_ascii_case(name));
    let mut out: Vec<(String, String)> = Vec::new();
    for (k, v) in custom {
        out.push((k.clone(), v.clone()));
    }
    if !has("user-agent") {
        out.push(("User-Agent".into(), DEFAULT_USER_AGENT.into()));
    }
    if !has("accept") {
        out.push((
            "Accept".into(),
            "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8".into(),
        ));
    }
    if !has("accept-language") {
        out.push(("Accept-Language".into(), "en-US,en;q=0.9".into()));
    }
    if !has("upgrade-insecure-requests") {
        out.push(("Upgrade-Insecure-Requests".into(), "1".into()));
    }
    if !has("sec-ch-ua") {
        out.push((
            "Sec-Ch-Ua".into(),
            "\"Google Chrome\";v=\"131\", \"Chromium\";v=\"131\", \"Not_A Brand\";v=\"24\"".into(),
        ));
    }
    if !has("sec-ch-ua-mobile") {
        out.push(("Sec-Ch-Ua-Mobile".into(), "?0".into()));
    }
    if !has("sec-ch-ua-platform") {
        out.push(("Sec-Ch-Ua-Platform".into(), "\"Windows\"".into()));
    }
    if !has("sec-fetch-dest") {
        out.push(("Sec-Fetch-Dest".into(), "document".into()));
    }
    if !has("sec-fetch-mode") {
        out.push(("Sec-Fetch-Mode".into(), "navigate".into()));
    }
    if !has("sec-fetch-site") {
        out.push(("Sec-Fetch-Site".into(), "none".into()));
    }
    if !has("sec-fetch-user") {
        out.push(("Sec-Fetch-User".into(), "?1".into()));
    }
    if !has("referer") {
        if let Some(scheme_end) = url.find("://") {
            let rest = &url[scheme_end + 3..];
            let host_end = rest.find('/').unwrap_or(rest.len());
            let origin = format!("{}/", &url[..scheme_end + 3 + host_end]);
            out.push(("Referer".into(), origin));
        }
    }
    out
}

/// Fallback HTTP fetch using system `curl` (OpenSSL + HTTP/2 TLS fingerprint) when
/// Cloudflare or a WAF rejects `ureq`'s rustls TLS fingerprint with 403/503.
fn curl_fallback_fetch(
    url: &str,
    method: &str,
    headers: &[(String, String)],
    body: &str,
) -> Option<(u16, serde_json::Map<String, serde_json::Value>, String)> {
    let mut cmd = std::process::Command::new("curl");
    cmd.args([
        "-sS",
        "-L",
        "--compressed",
        "--max-time",
        "25",
        "-i",
        "-X",
        if method.is_empty() { "GET" } else { method },
    ]);
    for (k, v) in headers {
        cmd.arg("-H").arg(format!("{}: {}", k, v));
    }
    if method != "GET" && method != "HEAD" && !body.is_empty() {
        cmd.arg("--data-raw").arg(body);
    }
    cmd.arg(url);

    let output = cmd.output().ok()?;
    if !output.status.success() {
        return None;
    }
    let raw = output.stdout;
    // With `-i` and `-L`, curl may output multiple HTTP header blocks (for redirects).
    // Walk through leading HTTP/ header blocks until we hit the final response body.
    let mut slice = raw.as_slice();
    let mut final_header_block: &[u8] = &[];
    loop {
        if !(slice.starts_with(b"HTTP/")) {
            break;
        }
        let sep_pos = slice
            .windows(4)
            .position(|w| w == b"\r\n\r\n")
            .map(|p| (p, 4))
            .or_else(|| slice.windows(2).position(|w| w == b"\n\n").map(|p| (p, 2)));
        let Some((pos, sep_len)) = sep_pos else {
            break;
        };
        final_header_block = &slice[..pos];
        slice = &slice[pos + sep_len..];
    }

    let hdr_str = String::from_utf8_lossy(final_header_block);
    let mut lines = hdr_str.lines();
    let status_line = lines.next()?;
    let status: u16 = status_line
        .split_whitespace()
        .nth(1)
        .and_then(|s| s.parse().ok())?;
    let mut hdrs = serde_json::Map::new();
    for line in lines {
        if let Some((k, v)) = line.split_once(':') {
            hdrs.insert(
                k.trim().to_ascii_lowercase(),
                serde_json::Value::String(v.trim().to_string()),
            );
        }
    }
    let body_text = String::from_utf8_lossy(slice).into_owned();
    Some((status, hdrs, body_text))
}

fn extract_host(url: &str) -> String {
    if let Some(rest) = url.split("://").nth(1) {
        rest.split('/').next().unwrap_or("").to_ascii_lowercase()
    } else {
        String::new()
    }
}

pub struct LnJsHost {
    agent: ureq::Agent,
    curl_hosts: Arc<Mutex<HashSet<String>>>,
}

impl LnJsHost {
    pub fn new() -> Self {
        let agent = ureq::Agent::config_builder()
            .timeout_global(Some(std::time::Duration::from_secs(20)))
            .user_agent(DEFAULT_USER_AGENT)
            .http_status_as_error(false)
            .build()
            .into();
        Self {
            agent,
            curl_hosts: Arc::new(Mutex::new(HashSet::new())),
        }
    }

    fn invoke_plugin(&self, store: &PluginStore, plugin_id: &str, call_js: &str) -> Result<String, String> {
        let script = store.get_script(plugin_id)?;
        let rt = Runtime::new().map_err(|e| format!("QuickJS runtime error: {}", e))?;
        let ctx = Context::full(&rt).map_err(|e| format!("QuickJS context error: {}", e))?;

        let dom = Arc::new(Mutex::new(DomStore::new()));
        let agent = self.agent.clone();
        let curl_hosts = self.curl_hosts.clone();

        ctx.with(|ctx| -> Result<(), String> {
            let globals = ctx.globals();

            let http_agent = agent.clone();
            let http_curl_hosts = curl_hosts.clone();
            let http_fn = Function::new(
                ctx.clone(),
                move |url: String, method: String, headers_json: String, body: String| -> String {
                    let custom_headers: HashMap<String, String> =
                        serde_json::from_str(&headers_json).unwrap_or_default();
                    let headers = default_browser_headers(&url, &custom_headers);
                    let m = method.to_ascii_uppercase();
                    let m_str = if m.is_empty() { "GET" } else { m.as_str() };
                    let host = extract_host(&url);

                    // Fast-path: if this host previously rejected ureq's rustls fingerprint
                    // with 403/503, skip the wasted ureq round-trip and use curl directly.
                    let prefer_curl = !host.is_empty()
                        && http_curl_hosts.lock().map(|s| s.contains(&host)).unwrap_or(false);
                    if prefer_curl {
                        if let Some((c_status, c_hdrs, c_body)) =
                            curl_fallback_fetch(&url, m_str, &headers, &body)
                        {
                            return serde_json::json!({
                                "ok": (200..300).contains(&c_status),
                                "status": c_status,
                                "url": url,
                                "headers": c_hdrs,
                                "body": c_body,
                            })
                            .to_string();
                        }
                    }

                    let resp_res = match m_str {
                        "POST" => {
                            let mut req = http_agent.post(&url);
                            for (k, v) in &headers {
                                req = req.header(k, v);
                            }
                            req.send(body.as_str())
                        }
                        "PUT" => {
                            let mut req = http_agent.put(&url);
                            for (k, v) in &headers {
                                req = req.header(k, v);
                            }
                            req.send(body.as_str())
                        }
                        "DELETE" => {
                            let mut req = http_agent.delete(&url);
                            for (k, v) in &headers {
                                req = req.header(k, v);
                            }
                            req.call()
                        }
                        _ => {
                            let mut req = http_agent.get(&url);
                            for (k, v) in &headers {
                                req = req.header(k, v);
                            }
                            req.call()
                        }
                    };
                    match resp_res {
                        Ok(mut resp) => {
                            let status = resp.status().as_u16();
                            if status == 403 || status == 503 {
                                if let Some((c_status, c_hdrs, c_body)) =
                                    curl_fallback_fetch(&url, m_str, &headers, &body)
                                {
                                    if c_status < 400 && !host.is_empty() {
                                        if let Ok(mut set) = http_curl_hosts.lock() {
                                            set.insert(host);
                                        }
                                    }
                                    return serde_json::json!({
                                        "ok": (200..300).contains(&c_status),
                                        "status": c_status,
                                        "url": url,
                                        "headers": c_hdrs,
                                        "body": c_body,
                                    })
                                    .to_string();
                                }
                            }
                            let mut hdrs = serde_json::Map::new();
                            for (k, v) in resp.headers().iter() {
                                if let Ok(vs) = v.to_str() {
                                    hdrs.insert(k.as_str().to_ascii_lowercase(), serde_json::Value::String(vs.to_string()));
                                }
                            }
                            let text = resp.body_mut().read_to_string().unwrap_or_default();
                            serde_json::json!({
                                "ok": (200..300).contains(&status),
                                "status": status,
                                "url": url,
                                "headers": hdrs,
                                "body": text,
                            })
                            .to_string()
                        }
                        Err(e) => {
                            if let Some((c_status, c_hdrs, c_body)) =
                                curl_fallback_fetch(&url, m_str, &headers, &body)
                            {
                                if c_status < 400 && !host.is_empty() {
                                    if let Ok(mut set) = http_curl_hosts.lock() {
                                        set.insert(host);
                                    }
                                }
                                return serde_json::json!({
                                    "ok": (200..300).contains(&c_status),
                                    "status": c_status,
                                    "url": url,
                                    "headers": c_hdrs,
                                    "body": c_body,
                                })
                                .to_string();
                            }
                            serde_json::json!({
                                "ok": false,
                                "status": 500,
                                "url": url,
                                "headers": {},
                                "body": format!("HTTP error: {}", e),
                            })
                            .to_string()
                        }
                    }
                },
            )
            .map_err(|e| e.to_string())?;
            globals.set("__kuroha_http_fetch", http_fn).map_err(|e| e.to_string())?;

            let d1 = dom.clone();
            globals
                .set(
                    "__kuroha_dom_load",
                    Function::new(ctx.clone(), move |html: String| -> i32 {
                        d1.lock().unwrap().load(html)
                    })
                    .map_err(|e| e.to_string())?,
                )
                .map_err(|e| e.to_string())?;

            let d2 = dom.clone();
            globals
                .set(
                    "__kuroha_dom_select",
                    Function::new(ctx.clone(), move |doc_id: i32, roots: String, sel: String| -> String {
                        let root_ids: Vec<usize> = serde_json::from_str(&roots).unwrap_or_else(|_| vec![0]);
                        let ids = d2.lock().unwrap().select(doc_id, &root_ids, &sel);
                        serde_json::to_string(&ids).unwrap_or_else(|_| "[]".into())
                    })
                    .map_err(|e| e.to_string())?,
                )
                .map_err(|e| e.to_string())?;

            let d3 = dom.clone();
            globals
                .set(
                    "__kuroha_dom_children",
                    Function::new(ctx.clone(), move |doc_id: i32, roots: String, sel: String| -> String {
                        let root_ids: Vec<usize> = serde_json::from_str(&roots).unwrap_or_default();
                        let ids = d3.lock().unwrap().children(doc_id, &root_ids, &sel);
                        serde_json::to_string(&ids).unwrap_or_else(|_| "[]".into())
                    })
                    .map_err(|e| e.to_string())?,
                )
                .map_err(|e| e.to_string())?;

            let d4 = dom.clone();
            globals
                .set(
                    "__kuroha_dom_text",
                    Function::new(ctx.clone(), move |doc_id: i32, ids_json: String| -> String {
                        let ids: Vec<usize> = serde_json::from_str(&ids_json).unwrap_or_default();
                        d4.lock().unwrap().text(doc_id, &ids)
                    })
                    .map_err(|e| e.to_string())?,
                )
                .map_err(|e| e.to_string())?;

            let d5 = dom.clone();
            globals
                .set(
                    "__kuroha_dom_html",
                    Function::new(ctx.clone(), move |doc_id: i32, ids_json: String| -> String {
                        let ids: Vec<usize> = serde_json::from_str(&ids_json).unwrap_or_default();
                        d5.lock().unwrap().html(doc_id, &ids, false)
                    })
                    .map_err(|e| e.to_string())?,
                )
                .map_err(|e| e.to_string())?;

            let d6 = dom.clone();
            globals
                .set(
                    "__kuroha_dom_outer_html",
                    Function::new(ctx.clone(), move |doc_id: i32, ids_json: String| -> String {
                        let ids: Vec<usize> = serde_json::from_str(&ids_json).unwrap_or_default();
                        d6.lock().unwrap().html(doc_id, &ids, true)
                    })
                    .map_err(|e| e.to_string())?,
                )
                .map_err(|e| e.to_string())?;

            let d7 = dom.clone();
            globals
                .set(
                    "__kuroha_dom_attr",
                    Function::new(ctx.clone(), move |doc_id: i32, ids_json: String, attr: String| -> String {
                        let ids: Vec<usize> = serde_json::from_str(&ids_json).unwrap_or_default();
                        d7.lock().unwrap().attr(doc_id, &ids, &attr)
                    })
                    .map_err(|e| e.to_string())?,
                )
                .map_err(|e| e.to_string())?;

            let d8 = dom.clone();
            globals
                .set(
                    "__kuroha_dom_remove",
                    Function::new(ctx.clone(), move |doc_id: i32, ids_json: String| {
                        let ids: Vec<usize> = serde_json::from_str(&ids_json).unwrap_or_default();
                        d8.lock().unwrap().remove(doc_id, &ids);
                    })
                    .map_err(|e| e.to_string())?,
                )
                .map_err(|e| e.to_string())?;

            globals
                .set(
                    "__kuroha_dom_walk_html",
                    Function::new(ctx.clone(), move |html: String| -> String {
                        walk_html_events(&html)
                    })
                    .map_err(|e| e.to_string())?,
                )
                .map_err(|e| e.to_string())?;

            ctx.eval::<(), _>(PRELUDE_JS)
                .map_err(|e| format!("Prelude JS error: {}", e))?;

            let load_src = format!(
                r#"
                var exports = {{}};
                var module = {{ exports: exports }};
                {script}
                var __plugin = (module.exports && module.exports.default) ? module.exports.default : (exports.default || module.exports || exports);
                if (typeof __plugin === 'function') {{ __plugin = new __plugin(); }}
                globalThis.__activePlugin = __plugin;
                "#
            );
            ctx.eval::<(), _>(load_src)
                .map_err(|e| format!("Plugin load error ({}): {}", plugin_id, e))?;

            let invoke_src = format!(
                r#"
                globalThis.__kuroha_done = false;
                globalThis.__kuroha_res = null;
                globalThis.__kuroha_err = null;
                (async function() {{
                    try {{
                        var plugin = globalThis.__activePlugin;
                        var res = await ({call_js});
                        globalThis.__kuroha_res = JSON.stringify(res);
                    }} catch (e) {{
                        globalThis.__kuroha_err = String(e) + (e && e.stack ? "\n" + String(e.stack) : "");
                    }} finally {{
                        globalThis.__kuroha_done = true;
                    }}
                }})();
                "#
            );
            ctx.eval::<(), _>(invoke_src)
                .map_err(|e| format!("Plugin invoke error ({}): {}", plugin_id, e))?;
            Ok::<(), String>(())
        })?;

        while rt.is_job_pending() {
            let _ = rt.execute_pending_job();
        }

        ctx.with(|ctx| {
            let globals = ctx.globals();
            let err: Option<String> = globals.get("__kuroha_err").ok().flatten();
            if let Some(e) = err {
                return Err(format!("Plugin error ({}): {}", plugin_id, e));
            }
            let res: Option<String> = globals.get("__kuroha_res").ok().flatten();
            res.ok_or_else(|| format!("Plugin ({}) did not resolve a result", plugin_id))
        })
    }

    pub fn get_popular(&self, store: &PluginStore, plugin_id: &str, page: u32) -> Result<Vec<NovelItem>, String> {
        let call = format!(
            "plugin.popularNovels({}, {{ showLatestNovels: false, filters: __cloneFilters(plugin.filters) }})",
            page
        );
        let raw = self.invoke_plugin(store, plugin_id, &call)?;
        parse_novel_list(&raw)
    }

    pub fn search(&self, store: &PluginStore, plugin_id: &str, query: &str, page: u32) -> Result<Vec<NovelItem>, String> {
        let q = serde_json::to_string(query).unwrap_or_else(|_| "\"\"".into());
        let call = format!("plugin.searchNovels({}, {})", q, page);
        let raw = self.invoke_plugin(store, plugin_id, &call)?;
        parse_novel_list(&raw)
    }

    pub fn get_details(&self, store: &PluginStore, plugin_id: &str, novel_path: &str) -> Result<NovelDetails, String> {
        let p = serde_json::to_string(novel_path).unwrap_or_else(|_| "\"\"".into());
        let call = format!("plugin.parseNovel({})", p);
        let raw = self.invoke_plugin(store, plugin_id, &call)?;
        let obj: serde_json::Value =
            serde_json::from_str(&raw).map_err(|e| format!("Invalid novel details JSON: {}", e))?;

        let chapters = obj
            .get("chapters")
            .and_then(|v| v.as_array())
            .map(|arr| {
                arr.iter()
                    .enumerate()
                    .filter_map(|(i, c)| {
                        let path = c
                            .get("path")
                            .or_else(|| c.get("url"))
                            .and_then(|v| v.as_str())?
                            .trim();
                        if path.is_empty() {
                            return None;
                        }
                        Some(NovelChapterItem {
                            name: c
                                .get("name")
                                .and_then(|v| v.as_str())
                                .unwrap_or(&format!("Chapter {}", i + 1))
                                .to_string(),
                            path: path.to_string(),
                            release_time: c
                                .get("releaseTime")
                                .and_then(|v| v.as_str())
                                .filter(|s| !s.is_empty())
                                .map(|s| s.to_string()),
                            chapter_number: c
                                .get("chapterNumber")
                                .and_then(|v| v.as_f64())
                                .map(|n| n as f32),
                            depth: 0,
                        })
                    })
                    .collect()
            })
            .unwrap_or_default();

        let genres = obj
            .get("genres")
            .and_then(|v| v.as_str())
            .map(|s| {
                s.split(|c| c == ',' || c == ';')
                    .map(|g| g.trim().to_string())
                    .filter(|g| !g.is_empty())
                    .collect()
            })
            .unwrap_or_default();

        Ok(NovelDetails {
            name: obj
                .get("name")
                .and_then(|v| v.as_str())
                .unwrap_or("Unknown")
                .to_string(),
            path: obj
                .get("path")
                .and_then(|v| v.as_str())
                .unwrap_or(novel_path)
                .to_string(),
            cover: obj
                .get("cover")
                .and_then(|v| v.as_str())
                .unwrap_or("")
                .to_string(),
            author: obj
                .get("author")
                .and_then(|v| v.as_str())
                .filter(|s| !s.is_empty())
                .map(|s| s.to_string()),
            status: obj
                .get("status")
                .and_then(|v| v.as_str())
                .filter(|s| !s.is_empty())
                .map(|s| s.to_string()),
            summary: obj
                .get("summary")
                .and_then(|v| v.as_str())
                .filter(|s| !s.is_empty())
                .map(|s| s.to_string()),
            genres,
            chapters,
        })
    }

    pub fn get_chapter_html(&self, store: &PluginStore, plugin_id: &str, chapter_path: &str) -> Result<String, String> {
        let p = serde_json::to_string(chapter_path).unwrap_or_else(|_| "\"\"".into());
        let call = format!("plugin.parseChapter({})", p);
        let raw = self.invoke_plugin(store, plugin_id, &call)?;
        Ok(serde_json::from_str::<String>(&raw).unwrap_or(raw))
    }
}

fn parse_novel_list(raw: &str) -> Result<Vec<NovelItem>, String> {
    let val: serde_json::Value =
        serde_json::from_str(raw).map_err(|e| format!("Invalid novel list JSON: {}", e))?;
    let Some(arr) = val.as_array() else {
        return Ok(Vec::new());
    };
    Ok(arr
        .iter()
        .filter_map(|item| {
            let path = item
                .get("path")
                .or_else(|| item.get("url"))
                .and_then(|v| v.as_str())?
                .trim();
            let name = item.get("name").and_then(|v| v.as_str())?.trim();
            if path.is_empty() || name.is_empty() {
                return None;
            }
            Some(NovelItem {
                name: name.to_string(),
                path: path.to_string(),
                cover: item
                    .get("cover")
                    .and_then(|v| v.as_str())
                    .unwrap_or("")
                    .to_string(),
            })
        })
        .collect())
}
