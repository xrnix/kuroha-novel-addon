use serde::{Deserialize, Serialize};

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct NovelPluginInfo {
    pub id: String,
    pub name: String,
    #[serde(default)]
    pub lang: String,
    #[serde(default)]
    pub version: String,
    #[serde(default)]
    pub site: String,
    #[serde(default)]
    pub icon_url: String,
    #[serde(default)]
    pub script_url: String,
    #[serde(default)]
    pub is_installed: bool,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct NovelItem {
    pub name: String,
    pub path: String,
    #[serde(default)]
    pub cover: String,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct NovelChapterItem {
    pub name: String,
    pub path: String,
    #[serde(default)]
    pub release_time: Option<String>,
    #[serde(default)]
    pub chapter_number: Option<f32>,
    #[serde(default)]
    pub depth: u32,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct NovelDetails {
    pub name: String,
    pub path: String,
    #[serde(default)]
    pub cover: String,
    #[serde(default)]
    pub author: Option<String>,
    #[serde(default)]
    pub status: Option<String>,
    #[serde(default)]
    pub summary: Option<String>,
    #[serde(default)]
    pub genres: Vec<String>,
    #[serde(default)]
    pub chapters: Vec<NovelChapterItem>,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct EpubChapterRef {
    pub title: String,
    pub href: String,
    #[serde(default)]
    pub depth: u32,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct EpubBook {
    pub title: String,
    #[serde(default)]
    pub author: Option<String>,
    #[serde(default)]
    pub description: Option<String>,
    #[serde(default)]
    pub cover_base64: Option<String>,
    #[serde(default)]
    pub chapters: Vec<EpubChapterRef>,
    #[serde(default)]
    pub is_drm_protected: bool,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "camelCase")]
pub enum NovelBlock {
    Heading {
        level: u8,
        text: String,
        char_offset: usize,
    },
    Paragraph {
        text: String,
        char_offset: usize,
    },
    Blockquote {
        text: String,
        char_offset: usize,
    },
    Image {
        src: String,
        alt: String,
        char_offset: usize,
    },
    Rule {
        char_offset: usize,
    },
}
