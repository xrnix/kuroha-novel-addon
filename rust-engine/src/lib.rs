pub mod epub;
pub mod html_blocks;
pub mod js_host;
pub mod models;
pub mod plugin_store;

use crate::js_host::LnJsHost;
use crate::models::{EpubBook, NovelBlock, NovelDetails, NovelItem, NovelPluginInfo};
use crate::plugin_store::PluginStore;
use std::path::{Path, PathBuf};

/// Platform-agnostic Novel Engine facade (used by the Desktop JSON-RPC sidecar
/// and ready for future Android JNI/UniFFI bindings).
pub struct NovelEngine {
    store: PluginStore,
    host: LnJsHost,
}

impl NovelEngine {
    pub fn new(data_dir: PathBuf) -> Self {
        Self {
            store: PluginStore::new(data_dir),
            host: LnJsHost::new(),
        }
    }

    pub fn get_repo_urls(&self) -> Vec<String> {
        self.store.get_repo_urls()
    }

    pub fn add_repo_url(&self, url: &str) -> Result<Vec<String>, String> {
        self.store.add_repo_url(url)
    }

    pub fn remove_repo_url(&self, url: &str) -> Result<Vec<String>, String> {
        self.store.remove_repo_url(url)
    }

    pub fn fetch_repo_plugins(&self, repo_url: &str) -> Result<Vec<NovelPluginInfo>, String> {
        self.store.fetch_repo_plugins(repo_url)
    }

    pub fn install_plugin(&self, plugin: NovelPluginInfo) -> Result<bool, String> {
        self.store.install_plugin(plugin)
    }

    pub fn uninstall_plugin(&self, plugin_id: &str) -> Result<bool, String> {
        self.store.uninstall_plugin(plugin_id)
    }

    pub fn get_installed_plugins(&self) -> Vec<NovelPluginInfo> {
        self.store.get_installed_plugins()
    }

    pub fn get_popular(&self, plugin_id: &str, page: u32) -> Result<Vec<NovelItem>, String> {
        self.host.get_popular(&self.store, plugin_id, page)
    }

    pub fn search(&self, plugin_id: &str, query: &str, page: u32) -> Result<Vec<NovelItem>, String> {
        self.host.search(&self.store, plugin_id, query, page)
    }

    pub fn get_details(&self, plugin_id: &str, novel_path: &str) -> Result<NovelDetails, String> {
        self.host.get_details(&self.store, plugin_id, novel_path)
    }

    pub fn get_chapter_html(&self, plugin_id: &str, chapter_path: &str) -> Result<String, String> {
        self.host.get_chapter_html(&self.store, plugin_id, chapter_path)
    }

    pub fn parse_epub(&self, path: &Path) -> Result<EpubBook, String> {
        epub::parse_epub(path)
    }

    pub fn read_epub_chapter_html(&self, path: &Path, href: &str) -> Result<String, String> {
        epub::read_epub_chapter_html(path, href)
    }

    pub fn parse_html_blocks(&self, html: &str) -> Vec<NovelBlock> {
        html_blocks::parse_html_blocks(html)
    }
}
