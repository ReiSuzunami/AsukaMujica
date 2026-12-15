import { formatDurationSec } from "./sanitize.mjs";

const CJK_OR_KANA_RE = /[\u3040-\u30FF\u4E00-\u9FFF]/;

const MESSAGES = {
  "zh-CN": {
    htmlLang: "zh-CN",
    wechatBanner: "点击右上角在浏览器中打开，再点「打开 Asuka Mujica 一起听」",
    notInstalledBanner: "未检测到 Asuka Mujica，请先下载安装，或复制链接粘贴到应用搜索框。",
    openAppCta: "打开 Asuka Mujica 一起听",
    copyLink: "复制链接",
    copiedLink: "已复制链接",
    downloadShort: "下载应用",
    downloadApp: "下载 Asuka Mujica",
    footerHint: "点击后将在 Asuka Mujica 中搜索此曲目；也可复制上方链接粘贴到搜索框查找。",
    homeMessage: "开源 MyGo Music 移动客户端",
    badLinkMessage: "这个分享链接不完整或来自旧版本，请更新应用后重新分享。",
    emptyDescFallback: "打开 Asuka Mujica 搜索这首曲目",
  },
  en: {
    htmlLang: "en",
    wechatBanner: "Tap the top-right menu to open in your browser, then tap Open Asuka Mujica to Listen.",
    notInstalledBanner:
      "Asuka Mujica not detected. Download the app below, or copy the link into its search bar.",
    openAppCta: "Open Asuka Mujica to Listen",
    copyLink: "Copy Link",
    copiedLink: "Link Copied",
    downloadShort: "Download App",
    downloadApp: "Download Asuka Mujica",
    footerHint: "Opens search for this track in Asuka Mujica, or paste the copied link into the search bar.",
    homeMessage: "Open-source MyGo Music mobile client",
    badLinkMessage: "This share link is incomplete or from an older version. Update the app and share it again.",
    emptyDescFallback: "Open Asuka Mujica to search for this track",
  },
};

function normalizeLangTag(raw) {
  if (typeof raw !== "string") return null;
  const tag = raw.trim().toLowerCase();
  if (!tag) return null;
  if (tag === "zh" || tag.startsWith("zh-")) return "zh-CN";
  if (tag === "en" || tag.startsWith("en-")) return "en";
  return null;
}

function parseAcceptLanguageDetailed(headerValue) {
  if (typeof headerValue !== "string" || !headerValue.trim()) {
    return { selected: null, excluded: new Set() };
  }
  const candidates = [];
  const excluded = new Set();
  const parts = headerValue.split(",");
  for (let i = 0; i < parts.length; i += 1) {
    const segs = parts[i].trim().split(";");
    const lang = normalizeLangTag(segs[0]);
    if (!lang) continue;
    let q = 1.0;
    let seenQ = false;
    let valid = true;
    for (let j = 1; j < segs.length; j += 1) {
      const param = segs[j].trim();
      if (/^q=/i.test(param)) {
        if (seenQ) {
          valid = false;
          break;
        }
        seenQ = true;
        const m = param.match(/^q=(0(?:\.\d{1,3})?|1(?:\.0{1,3})?)$/i);
        if (!m) {
          valid = false;
          break;
        }
        q = Number.parseFloat(m[1]);
      }
    }
    if (!valid) continue;
    if (q === 0) {
      excluded.add(lang);
    } else if (q > 0) {
      candidates.push({ lang, q, idx: i });
    }
  }
  const eligible = candidates.filter((c) => !excluded.has(c.lang));
  if (eligible.length === 0) {
    return { selected: null, excluded };
  }
  eligible.sort((a, b) => (b.q !== a.q ? b.q - a.q : a.idx - b.idx));
  return { selected: eligible[0].lang, excluded };
}

/**
 * Parses HTTP Accept-Language header by q-weight and selects the best supported locale ("zh-CN" | "en").
 */
export function parseAcceptLanguage(headerValue) {
  return parseAcceptLanguageDetailed(headerValue).selected;
}

/**
 * Resolves effective page/OG locale:
 * 1. Explicit optional ?lang=zh-CN / ?lang=en override
 * 2. Browser Accept-Language header (honoring q=0 exclusions and rejecting duplicate/malformed q)
 * 3. Script heuristic for bots without Accept-Language (CJK/Kana -> zh-CN, else en)
 */
export function resolveLocale({ queryLang = "", acceptLanguage = "", title = "", artist = "", album = "" } = {}) {
  const explicit = normalizeLangTag(queryLang);
  if (explicit) return explicit;
  const { selected, excluded } = parseAcceptLanguageDetailed(acceptLanguage);
  if (selected) return selected;
  const heuristic = CJK_OR_KANA_RE.test(`${title} ${artist} ${album}`)
    ? "zh-CN"
    : title || artist || album
      ? "en"
      : "zh-CN";
  if (excluded.has(heuristic)) {
    const alt = heuristic === "zh-CN" ? "en" : "zh-CN";
    if (!excluded.has(alt)) return alt;
  }
  return heuristic;
}

export function getMessages(locale) {
  return MESSAGES[locale] || MESSAGES["zh-CN"];
}

/**
 * Builds Plan-B Open Graph title and natural-sentence description (no dot separators, no parentheses,
 * compact 1m20s duration, deduplicated single album).
 */
export function buildOgCopy(locale, { title, artist, album, durationSec }) {
  const t = getMessages(locale);
  const durationLabel = formatDurationSec(durationSec);
  const distinctAlbum =
    album && album.trim().toLowerCase() !== title.trim().toLowerCase() ? album : "";

  if (locale === "en") {
    const ogTitle = `Listen to “${title}” Together`;
    const parts = [];
    if (artist) parts.push(`By ${artist}`);
    if (distinctAlbum) parts.push(artist ? `from ${distinctAlbum}` : `From ${distinctAlbum}`);
    if (durationLabel) parts.push(parts.length > 0 ? durationLabel : `Duration ${durationLabel}`);
    const ogDesc = parts.length > 0 ? parts.join(", ") : t.emptyDescFallback;
    return { ogTitle, ogDesc, durationLabel, distinctAlbum };
  }

  const ogTitle = `一起听《${title}》`;
  const parts = [];
  if (artist) parts.push(`${artist} 演唱`);
  if (distinctAlbum) parts.push(`收录于《${distinctAlbum}》`);
  if (durationLabel) parts.push(`时长 ${durationLabel}`);
  const ogDesc = parts.length > 0 ? parts.join("，") : t.emptyDescFallback;
  return { ogTitle, ogDesc, durationLabel, distinctAlbum };
}
