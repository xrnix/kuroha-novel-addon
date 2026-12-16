use crate::models::{EpubBook, EpubChapterRef};
use base64::Engine as _;
use std::collections::HashMap;
use std::fs::File;
use std::io::Read;
use std::path::Path;
use zip::ZipArchive;

fn read_zip_string(zip: &mut ZipArchive<File>, name: &str) -> Result<String, String> {
    let mut entry = zip
        .by_name(name)
        .map_err(|e| format!("EPUB entry '{}' not found: {}", name, e))?;
    let mut bytes = Vec::new();
    entry
        .read_to_end(&mut bytes)
        .map_err(|e| format!("Failed reading '{}': {}", name, e))?;
    Ok(String::from_utf8_lossy(&bytes).into_owned())
}

fn read_zip_bytes(zip: &mut ZipArchive<File>, name: &str) -> Option<Vec<u8>> {
    let mut entry = zip.by_name(name).ok()?;
    let mut bytes = Vec::new();
    entry.read_to_end(&mut bytes).ok()?;
    Some(bytes)
}

fn resolve_rel(base_dir: &str, href: &str) -> String {
    let clean = href.split('#').next().unwrap_or(href);
    let decoded = urlencoding::decode(clean)
        .map(|c| c.into_owned())
        .unwrap_or_else(|_| clean.to_string());
    if base_dir.is_empty() || decoded.starts_with('/') {
        return decoded.trim_start_matches('/').to_string();
    }
    let mut parts: Vec<&str> = base_dir.split('/').filter(|s| !s.is_empty()).collect();
    for seg in decoded.split('/') {
        match seg {
            "" | "." => {}
            ".." => {
                parts.pop();
            }
            other => parts.push(other),
        }
    }
    parts.join("/")
}

fn parse_ncx_navpoints(
    node: roxmltree::Node<'_, '_>,
    ncx_dir: &str,
    depth: u32,
    out: &mut Vec<EpubChapterRef>,
) {
    for child in node.children().filter(|n| n.is_element() && n.tag_name().name() == "navPoint") {
        let title = child
            .descendants()
            .find(|n| n.is_element() && n.tag_name().name() == "text")
            .and_then(|n| n.text())
            .map(|s| s.trim().to_string())
            .unwrap_or_default();
        let src = child
            .children()
            .find(|n| n.is_element() && n.tag_name().name() == "content")
            .and_then(|n| n.attribute("src"))
            .unwrap_or("");
        if !title.is_empty() && !src.is_empty() {
            out.push(EpubChapterRef {
                title,
                href: resolve_rel(ncx_dir, src),
                depth,
            });
        }
        parse_ncx_navpoints(child, ncx_dir, depth + 1, out);
    }
}

fn parse_nav_ol(
    ol: roxmltree::Node<'_, '_>,
    nav_dir: &str,
    depth: u32,
    out: &mut Vec<EpubChapterRef>,
) {
    for li in ol.children().filter(|n| n.is_element() && n.tag_name().name() == "li") {
        if let Some(a) = li.children().find(|n| n.is_element() && n.tag_name().name() == "a") {
            let title = a
                .descendants()
                .filter_map(|n| n.text())
                .collect::<Vec<_>>()
                .join(" ")
                .trim()
                .to_string();
            if let Some(href) = a.attribute("href") {
                if !title.is_empty() {
                    out.push(EpubChapterRef {
                        title,
                        href: resolve_rel(nav_dir, href),
                        depth,
                    });
                }
            }
        }
        for sub_ol in li.children().filter(|n| n.is_element() && n.tag_name().name() == "ol") {
            parse_nav_ol(sub_ol, nav_dir, depth + 1, out);
        }
    }
}

pub fn parse_epub(path: &Path) -> Result<EpubBook, String> {
    let file = File::open(path).map_err(|e| format!("Cannot open EPUB: {}", e))?;
    let mut zip = ZipArchive::new(file).map_err(|e| format!("Invalid EPUB zip: {}", e))?;

    let is_drm_protected = zip
        .by_name("META-INF/encryption.xml")
        .ok()
        .map(|mut e| {
            let mut s = String::new();
            let _ = e.read_to_string(&mut s);
            s.contains("EncryptedData") && !s.contains("font")
        })
        .unwrap_or(false);

    let container_xml = read_zip_string(&mut zip, "META-INF/container.xml")?;
    let container_doc = roxmltree::Document::parse(&container_xml)
        .map_err(|e| format!("Invalid container.xml: {}", e))?;
    let opf_path = container_doc
        .descendants()
        .find(|n| n.is_element() && n.tag_name().name() == "rootfile")
        .and_then(|n| n.attribute("full-path"))
        .ok_or_else(|| "Missing rootfile full-path in container.xml".to_string())?
        .to_string();

    let opf_dir = opf_path
        .rsplit_once('/')
        .map(|(d, _)| d.to_string())
        .unwrap_or_default();
    let opf_xml = read_zip_string(&mut zip, &opf_path)?;
    let opf_doc =
        roxmltree::Document::parse(&opf_xml).map_err(|e| format!("Invalid OPF XML: {}", e))?;

    let title = opf_doc
        .descendants()
        .find(|n| n.is_element() && n.tag_name().name() == "title")
        .and_then(|n| n.text())
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| {
            path.file_stem()
                .and_then(|s| s.to_str())
                .unwrap_or("Untitled EPUB")
                .to_string()
        });

    let author = opf_doc
        .descendants()
        .find(|n| n.is_element() && n.tag_name().name() == "creator")
        .and_then(|n| n.text())
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty());

    let description = opf_doc
        .descendants()
        .find(|n| n.is_element() && n.tag_name().name() == "description")
        .and_then(|n| n.text())
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty());

    let mut manifest: HashMap<String, (String, String, String)> = HashMap::new();
    let mut cover_id: Option<String> = None;
    let mut nav_href: Option<String> = None;
    let mut ncx_href: Option<String> = None;

    for meta in opf_doc
        .descendants()
        .filter(|n| n.is_element() && n.tag_name().name() == "meta")
    {
        if meta.attribute("name") == Some("cover") {
            if let Some(c) = meta.attribute("content") {
                cover_id = Some(c.to_string());
            }
        }
    }

    for item in opf_doc
        .descendants()
        .filter(|n| n.is_element() && n.tag_name().name() == "item")
    {
        let id = item.attribute("id").unwrap_or("").to_string();
        let href = item.attribute("href").unwrap_or("").to_string();
        let media_type = item.attribute("media-type").unwrap_or("").to_string();
        let props = item.attribute("properties").unwrap_or("").to_string();
        if props.split_whitespace().any(|p| p == "nav") {
            nav_href = Some(resolve_rel(&opf_dir, &href));
        }
        if media_type == "application/x-dtbncx+xml" || id.eq_ignore_ascii_case("ncx") {
            ncx_href = Some(resolve_rel(&opf_dir, &href));
        }
        if cover_id.is_none() && props.split_whitespace().any(|p| p == "cover-image") {
            cover_id = Some(id.clone());
        }
        if !id.is_empty() {
            manifest.insert(id, (href, media_type, props));
        }
    }

    let cover_base64 = cover_id
        .and_then(|cid| manifest.get(&cid))
        .map(|(href, _, _)| resolve_rel(&opf_dir, href))
        .and_then(|full| read_zip_bytes(&mut zip, &full))
        .map(|bytes| base64::engine::general_purpose::STANDARD.encode(bytes));

    let mut chapters: Vec<EpubChapterRef> = Vec::new();

    // Prefer EPUB 3 nav.xhtml ToC
    if let Some(ref nav_path) = nav_href {
        if let Ok(nav_xml) = read_zip_string(&mut zip, nav_path) {
            if let Ok(nav_doc) = roxmltree::Document::parse(&nav_xml) {
                let nav_dir = nav_path.rsplit_once('/').map(|(d, _)| d).unwrap_or("");
                if let Some(ol) = nav_doc
                    .descendants()
                    .find(|n| n.is_element() && n.tag_name().name() == "nav")
                    .and_then(|nav| {
                        nav.descendants()
                            .find(|n| n.is_element() && n.tag_name().name() == "ol")
                    })
                {
                    parse_nav_ol(ol, nav_dir, 0, &mut chapters);
                }
            }
        }
    }

    // Fallback to EPUB 2 toc.ncx
    if chapters.is_empty() {
        if let Some(ref ncx_path) = ncx_href {
            if let Ok(ncx_xml) = read_zip_string(&mut zip, ncx_path) {
                if let Ok(ncx_doc) = roxmltree::Document::parse(&ncx_xml) {
                    let ncx_dir = ncx_path.rsplit_once('/').map(|(d, _)| d).unwrap_or("");
                    if let Some(nav_map) = ncx_doc
                        .descendants()
                        .find(|n| n.is_element() && n.tag_name().name() == "navMap")
                    {
                        parse_ncx_navpoints(nav_map, ncx_dir, 0, &mut chapters);
                    }
                }
            }
        }
    }

    // Final fallback: OPF spine order
    if chapters.is_empty() {
        let mut idx = 1usize;
        for itemref in opf_doc
            .descendants()
            .filter(|n| n.is_element() && n.tag_name().name() == "itemref")
        {
            if let Some(idref) = itemref.attribute("idref") {
                if let Some((href, _, _)) = manifest.get(idref) {
                    chapters.push(EpubChapterRef {
                        title: format!("Chapter {}", idx),
                        href: resolve_rel(&opf_dir, href),
                        depth: 0,
                    });
                    idx += 1;
                }
            }
        }
    }

    Ok(EpubBook {
        title,
        author,
        description,
        cover_base64,
        chapters,
        is_drm_protected,
    })
}

pub fn read_epub_chapter_html(path: &Path, href: &str) -> Result<String, String> {
    let file = File::open(path).map_err(|e| format!("Cannot open EPUB: {}", e))?;
    let mut zip = ZipArchive::new(file).map_err(|e| format!("Invalid EPUB zip: {}", e))?;
    let clean = href.split('#').next().unwrap_or(href).trim_start_matches('/');
    read_zip_string(&mut zip, clean)
}
