use kuroha_novels::models::NovelPluginInfo;
use kuroha_novels::NovelEngine;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::io::{self, BufRead, Write};
use std::path::PathBuf;

#[derive(Deserialize)]
struct RpcRequest {
    id: Value,
    method: String,
    #[serde(default)]
    params: Value,
}

#[derive(Serialize)]
struct RpcResponse {
    id: Value,
    #[serde(skip_serializing_if = "Option::is_none")]
    result: Option<Value>,
    #[serde(skip_serializing_if = "Option::is_none")]
    error: Option<String>,
}

fn default_data_dir() -> PathBuf {
    let mut args = std::env::args().skip(1);
    while let Some(arg) = args.next() {
        if arg == "--data-dir" {
            if let Some(dir) = args.next() {
                return PathBuf::from(dir);
            }
        }
    }
    if let Ok(xdg) = std::env::var("XDG_DATA_HOME") {
        return PathBuf::from(xdg).join("kuroha-novel-addon");
    }
    if let Ok(home) = std::env::var("HOME") {
        return PathBuf::from(home).join(".local/share/kuroha-novel-addon");
    }
    PathBuf::from(".kuroha-novel-addon")
}

fn dispatch(engine: &NovelEngine, method: &str, params: &Value) -> Result<Value, String> {
    match method {
        "ping" => Ok(json!({ "ok": true, "version": env!("CARGO_PKG_VERSION"), "apiVersion": 1 })),
        "getRepoUrls" => Ok(json!(engine.get_repo_urls())),
        "addRepoUrl" => {
            let url = params.get("url").and_then(Value::as_str).unwrap_or("");
            Ok(json!(engine.add_repo_url(url)?))
        }
        "removeRepoUrl" => {
            let url = params.get("url").and_then(Value::as_str).unwrap_or("");
            Ok(json!(engine.remove_repo_url(url)?))
        }
        "fetchRepoPlugins" => {
            let url = params.get("repoUrl").and_then(Value::as_str).unwrap_or("");
            Ok(json!(engine.fetch_repo_plugins(url)?))
        }
        "installPlugin" => {
            let plugin: NovelPluginInfo = serde_json::from_value(
                params.get("plugin").cloned().unwrap_or(Value::Null),
            )
            .map_err(|e| format!("Invalid plugin payload: {}", e))?;
            Ok(json!(engine.install_plugin(plugin)?))
        }
        "uninstallPlugin" => {
            let id = params.get("pluginId").and_then(Value::as_str).unwrap_or("");
            Ok(json!(engine.uninstall_plugin(id)?))
        }
        "getInstalledPlugins" => Ok(json!(engine.get_installed_plugins())),
        "getPopular" => {
            let id = params.get("pluginId").and_then(Value::as_str).unwrap_or("");
            let page = params.get("page").and_then(Value::as_u64).unwrap_or(1) as u32;
            Ok(json!(engine.get_popular(id, page)?))
        }
        "search" => {
            let id = params.get("pluginId").and_then(Value::as_str).unwrap_or("");
            let query = params.get("query").and_then(Value::as_str).unwrap_or("");
            let page = params.get("page").and_then(Value::as_u64).unwrap_or(1) as u32;
            Ok(json!(engine.search(id, query, page)?))
        }
        "getDetails" => {
            let id = params.get("pluginId").and_then(Value::as_str).unwrap_or("");
            let path = params.get("novelPath").and_then(Value::as_str).unwrap_or("");
            Ok(json!(engine.get_details(id, path)?))
        }
        "getChapterHtml" => {
            let id = params.get("pluginId").and_then(Value::as_str).unwrap_or("");
            let path = params.get("chapterPath").and_then(Value::as_str).unwrap_or("");
            Ok(json!(engine.get_chapter_html(id, path)?))
        }
        "parseEpub" => {
            let path = params.get("path").and_then(Value::as_str).unwrap_or("");
            Ok(json!(engine.parse_epub(std::path::Path::new(path))?))
        }
        "readEpubChapterHtml" => {
            let path = params.get("path").and_then(Value::as_str).unwrap_or("");
            let href = params.get("href").and_then(Value::as_str).unwrap_or("");
            Ok(json!(engine.read_epub_chapter_html(std::path::Path::new(path), href)?))
        }
        "parseHtmlBlocks" => {
            let html = params.get("html").and_then(Value::as_str).unwrap_or("");
            Ok(json!(engine.parse_html_blocks(html)))
        }
        other => Err(format!("Unknown RPC method '{}'", other)),
    }
}

fn main() {
    let engine = NovelEngine::new(default_data_dir());
    let stdin = io::stdin();
    let mut stdout = io::stdout();

    for line in stdin.lock().lines() {
        let Ok(line) = line else { break };
        let trimmed = line.trim();
        if trimmed.is_empty() {
            continue;
        }
        let resp = match serde_json::from_str::<RpcRequest>(trimmed) {
            Ok(req) => match dispatch(&engine, &req.method, &req.params) {
                Ok(val) => RpcResponse {
                    id: req.id,
                    result: Some(val),
                    error: None,
                },
                Err(err) => RpcResponse {
                    id: req.id,
                    result: None,
                    error: Some(err),
                },
            },
            Err(e) => RpcResponse {
                id: Value::Null,
                result: None,
                error: Some(format!("Malformed JSON-RPC request: {}", e)),
            },
        };
        if let Ok(out) = serde_json::to_string(&resp) {
            let _ = writeln!(stdout, "{}", out);
            let _ = stdout.flush();
        }
    }
}
