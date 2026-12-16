use crate::models::NovelPluginInfo;
use std::fs;
use std::path::PathBuf;

pub struct PluginStore {
    data_dir: PathBuf,
    agent: ureq::Agent,
}

impl PluginStore {
    pub fn new(data_dir: PathBuf) -> Self {
        let _ = fs::create_dir_all(data_dir.join("plugins"));
        let agent = ureq::Agent::config_builder()
            .timeout_global(Some(std::time::Duration::from_secs(25)))
            .user_agent("Kuroha-Novel-Addon/0.2.0")
            .build()
            .into();
        Self { data_dir, agent }
    }

    fn repos_file(&self) -> PathBuf {
        self.data_dir.join("repos.json")
    }

    fn installed_file(&self) -> PathBuf {
        self.data_dir.join("installed.json")
    }

    fn script_path(&self, plugin_id: &str) -> PathBuf {
        let safe: String = plugin_id
            .chars()
            .map(|c| if c.is_ascii_alphanumeric() || c == '-' || c == '_' { c } else { '_' })
            .collect();
        self.data_dir.join("plugins").join(format!("{}.js", safe))
    }

    pub fn get_repo_urls(&self) -> Vec<String> {
        fs::read_to_string(self.repos_file())
            .ok()
            .and_then(|s| serde_json::from_str::<Vec<String>>(&s).ok())
            .unwrap_or_default()
    }

    pub fn add_repo_url(&self, url: &str) -> Result<Vec<String>, String> {
        let clean = url.trim().to_string();
        if clean.is_empty() {
            return Err("Repository URL cannot be empty".into());
        }
        let mut repos = self.get_repo_urls();
        if !repos.iter().any(|u| u == &clean) {
            repos.push(clean);
            let json = serde_json::to_string_pretty(&repos).map_err(|e| e.to_string())?;
            fs::write(self.repos_file(), json).map_err(|e| e.to_string())?;
        }
        Ok(repos)
    }

    pub fn remove_repo_url(&self, url: &str) -> Result<Vec<String>, String> {
        let mut repos = self.get_repo_urls();
        repos.retain(|u| u != url.trim());
        let json = serde_json::to_string_pretty(&repos).map_err(|e| e.to_string())?;
        fs::write(self.repos_file(), json).map_err(|e| e.to_string())?;
        Ok(repos)
    }

    pub fn get_installed_plugins(&self) -> Vec<NovelPluginInfo> {
        fs::read_to_string(self.installed_file())
            .ok()
            .and_then(|s| serde_json::from_str::<Vec<NovelPluginInfo>>(&s).ok())
            .unwrap_or_default()
    }

    fn save_installed_plugins(&self, list: &[NovelPluginInfo]) -> Result<(), String> {
        let json = serde_json::to_string_pretty(list).map_err(|e| e.to_string())?;
        fs::write(self.installed_file(), json).map_err(|e| e.to_string())
    }

    pub fn fetch_repo_plugins(&self, repo_url: &str) -> Result<Vec<NovelPluginInfo>, String> {
        let mut resp = self
            .agent
            .get(repo_url.trim())
            .call()
            .map_err(|e| format!("Failed fetching repo {}: {}", repo_url, e))?;
        let body = resp
            .body_mut()
            .read_to_string()
            .map_err(|e| format!("Failed reading repo response: {}", e))?;
        let val: serde_json::Value =
            serde_json::from_str(&body).map_err(|e| format!("Invalid LNReader repo JSON: {}", e))?;
        let arr = val
            .as_array()
            .ok_or_else(|| "Expected JSON array of LNReader v3 plugins".to_string())?;

        let installed_ids: std::collections::HashSet<String> = self
            .get_installed_plugins()
            .into_iter()
            .map(|p| p.id)
            .collect();

        let mut out = Vec::with_capacity(arr.len());
        for item in arr {
            let id = item.get("id").and_then(|v| v.as_str()).unwrap_or("").trim();
            let name = item.get("name").and_then(|v| v.as_str()).unwrap_or("").trim();
            let script_url = item
                .get("url")
                .or_else(|| item.get("scriptUrl"))
                .and_then(|v| v.as_str())
                .unwrap_or("")
                .trim();
            if id.is_empty() || name.is_empty() || script_url.is_empty() {
                continue;
            }
            out.push(NovelPluginInfo {
                id: id.to_string(),
                name: name.to_string(),
                lang: item.get("lang").and_then(|v| v.as_str()).unwrap_or("").to_string(),
                version: item.get("version").and_then(|v| v.as_str()).unwrap_or("").to_string(),
                site: item.get("site").and_then(|v| v.as_str()).unwrap_or("").to_string(),
                icon_url: item
                    .get("iconUrl")
                    .and_then(|v| v.as_str())
                    .unwrap_or("")
                    .to_string(),
                script_url: script_url.to_string(),
                is_installed: installed_ids.contains(id),
            });
        }
        Ok(out)
    }

    pub fn install_plugin(&self, mut plugin: NovelPluginInfo) -> Result<bool, String> {
        let mut resp = self
            .agent
            .get(plugin.script_url.trim())
            .call()
            .map_err(|e| format!("Failed downloading plugin {}: {}", plugin.id, e))?;
        let script = resp
            .body_mut()
            .read_to_string()
            .map_err(|e| format!("Failed reading plugin script: {}", e))?;
        fs::write(self.script_path(&plugin.id), script).map_err(|e| e.to_string())?;

        plugin.is_installed = true;
        let mut installed = self.get_installed_plugins();
        installed.retain(|p| p.id != plugin.id);
        installed.push(plugin);
        installed.sort_by(|a, b| a.name.to_lowercase().cmp(&b.name.to_lowercase()));
        self.save_installed_plugins(&installed)?;
        Ok(true)
    }

    pub fn uninstall_plugin(&self, plugin_id: &str) -> Result<bool, String> {
        let _ = fs::remove_file(self.script_path(plugin_id));
        let mut installed = self.get_installed_plugins();
        installed.retain(|p| p.id != plugin_id);
        self.save_installed_plugins(&installed)?;
        Ok(true)
    }

    pub fn get_script(&self, plugin_id: &str) -> Result<String, String> {
        fs::read_to_string(self.script_path(plugin_id))
            .map_err(|_| format!("Novel plugin '{}' is not installed", plugin_id))
    }
}
