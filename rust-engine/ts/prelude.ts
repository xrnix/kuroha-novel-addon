// TypeScript contract for Kuroha's LNReader v3 QuickJS host bridge.
// Compiled runtime bundle lives in ../src/prelude.js (embedded via include_str!).

export interface NativeHttpResponse {
  status: number;
  url: string;
  headers: Record<string, string>;
  body: string;
}

declare global {
  function __kuroha_http_fetch(url: string, method: string, headersJson: string, body: string): string;
  function __kuroha_dom_load(html: string): number;
  function __kuroha_dom_select(docId: number, rootIdsJson: string, selector: string): string;
  function __kuroha_dom_children(docId: number, rootIdsJson: string, selector: string): string;
  function __kuroha_dom_text(docId: number, idsJson: string): string;
  function __kuroha_dom_html(docId: number, idsJson: string): string;
  function __kuroha_dom_outer_html(docId: number, idsJson: string): string;
  function __kuroha_dom_attr(docId: number, idsJson: string, attrName: string): string;
  function __kuroha_dom_remove(docId: number, idsJson: string): void;
}

export interface LnReaderPlugin {
  id: string;
  name: string;
  site: string;
  version: string;
  filters?: Record<string, unknown>;
  popularNovels(pageNo: number, options?: { showLatestNovels?: boolean; filters?: Record<string, unknown> }): Promise<Array<{ name: string; path: string; cover?: string }>>;
  searchNovels(searchTerm: string, pageNo: number): Promise<Array<{ name: string; path: string; cover?: string }>>;
  parseNovel(novelPath: string): Promise<{
    name: string;
    path?: string;
    cover?: string;
    author?: string;
    status?: string;
    summary?: string;
    genres?: string;
    chapters?: Array<{ name: string; path: string; releaseTime?: string; chapterNumber?: number }>;
  }>;
  parseChapter(chapterPath: string): Promise<string>;
}
