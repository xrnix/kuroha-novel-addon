use crate::models::NovelBlock;
use scraper::{ElementRef, Html, Node};

/// Parse chapter HTML into structured, platform-agnostic `NovelBlock`s with
/// deterministic character offsets compatible with cross-device progress sync.
pub fn parse_html_blocks(html: &str) -> Vec<NovelBlock> {
    let doc = Html::parse_fragment(html);
    let mut blocks = Vec::new();
    let mut cursor: usize = 0;

    fn clean_ws(s: &str) -> String {
        let mut out = String::with_capacity(s.len());
        let mut last_space = true;
        for ch in s.chars() {
            if ch.is_whitespace() {
                if !last_space {
                    out.push(' ');
                    last_space = true;
                }
            } else {
                out.push(ch);
                last_space = false;
            }
        }
        out.trim().to_string()
    }

    fn collect_text(el: ElementRef<'_>) -> String {
        let mut buf = String::new();
        for node in el.descendants() {
            match node.value() {
                Node::Text(t) => buf.push_str(t),
                Node::Element(e) if e.name().eq_ignore_ascii_case("br") => buf.push('\n'),
                _ => {}
            }
        }
        buf
    }

    fn walk(el: ElementRef<'_>, out: &mut Vec<NovelBlock>, cursor: &mut usize) {
        let tag = el.value().name().to_ascii_lowercase();
        if matches!(tag.as_str(), "script" | "style" | "noscript" | "svg" | "nav") {
            return;
        }
        match tag.as_str() {
            "h1" | "h2" | "h3" | "h4" | "h5" | "h6" => {
                let text = clean_ws(&collect_text(el));
                if !text.is_empty() {
                    let level = tag.as_bytes()[1].saturating_sub(b'0').clamp(1, 6);
                    let len = text.chars().count();
                    out.push(NovelBlock::Heading {
                        level,
                        text,
                        char_offset: *cursor,
                    });
                    *cursor += len + 1;
                }
            }
            "hr" => {
                out.push(NovelBlock::Rule { char_offset: *cursor });
            }
            "img" => {
                let src = el
                    .value()
                    .attr("src")
                    .or_else(|| el.value().attr("data-src"))
                    .unwrap_or("")
                    .trim()
                    .to_string();
                if !src.is_empty() {
                    let alt = el.value().attr("alt").unwrap_or("").trim().to_string();
                    out.push(NovelBlock::Image {
                        src,
                        alt,
                        char_offset: *cursor,
                    });
                }
            }
            "blockquote" => {
                let text = clean_ws(&collect_text(el));
                if !text.is_empty() {
                    let len = text.chars().count();
                    out.push(NovelBlock::Blockquote {
                        text,
                        char_offset: *cursor,
                    });
                    *cursor += len + 1;
                }
            }
            "p" | "li" => {
                for child in el.children() {
                    if let Some(child_el) = ElementRef::wrap(child) {
                        if child_el.value().name().eq_ignore_ascii_case("img") {
                            walk(child_el, out, cursor);
                        }
                    }
                }
                let raw = collect_text(el);
                for seg in raw.split('\n') {
                    let text = clean_ws(seg);
                    if !text.is_empty() {
                        let len = text.chars().count();
                        out.push(NovelBlock::Paragraph {
                            text,
                            char_offset: *cursor,
                        });
                        *cursor += len + 1;
                    }
                }
            }
            _ => {
                let mut inline_buf = String::new();
                for child in el.children() {
                    match child.value() {
                        Node::Text(t) => inline_buf.push_str(t),
                        Node::Element(e) if e.name().eq_ignore_ascii_case("br") => {
                            let text = clean_ws(&inline_buf);
                            inline_buf.clear();
                            if !text.is_empty() {
                                let len = text.chars().count();
                                out.push(NovelBlock::Paragraph {
                                    text,
                                    char_offset: *cursor,
                                });
                                *cursor += len + 1;
                            }
                        }
                        Node::Element(e)
                            if matches!(
                                e.name().to_ascii_lowercase().as_str(),
                                "span" | "em" | "i" | "b" | "strong" | "a" | "u" | "small" | "sub" | "sup"
                            ) =>
                        {
                            if let Some(child_el) = ElementRef::wrap(child) {
                                inline_buf.push_str(&collect_text(child_el));
                            }
                        }
                        Node::Element(_) => {
                            let text = clean_ws(&inline_buf);
                            inline_buf.clear();
                            if !text.is_empty() {
                                let len = text.chars().count();
                                out.push(NovelBlock::Paragraph {
                                    text,
                                    char_offset: *cursor,
                                });
                                *cursor += len + 1;
                            }
                            if let Some(child_el) = ElementRef::wrap(child) {
                                walk(child_el, out, cursor);
                            }
                        }
                        _ => {}
                    }
                }
                let text = clean_ws(&inline_buf);
                if !text.is_empty() {
                    let len = text.chars().count();
                    out.push(NovelBlock::Paragraph {
                        text,
                        char_offset: *cursor,
                    });
                    *cursor += len + 1;
                }
            }
        }
    }

    walk(doc.root_element(), &mut blocks, &mut cursor);

    if blocks.is_empty() {
        let fallback = clean_ws(html);
        if !fallback.is_empty() {
            blocks.push(NovelBlock::Paragraph {
                text: fallback,
                char_offset: 0,
            });
        }
    }
    blocks
}
