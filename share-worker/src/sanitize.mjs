export const MAX_TITLE_CHARS = 80;
export const MAX_ARTIST_CHARS = 60;
export const MAX_ALBUM_CHARS = 80;
export const MAX_DURATION_SEC = 86400;
export const DEFAULT_GITHUB_RELEASES_URL =
  "https://github.com/ReiSuzunami/AsukaMujica/releases/latest";

const EMBEDDED_URL_RE = /https?:\/\/[^\s<>"')\]}]+/gi;
const LINE_OR_SPACE_CTRL_RE = /[\r\n\t\u3000]/g;
const DROP_CTRL_BIDI_RE = /[\x00-\x1F\x7F-\x9F\u202A-\u202E\u2066-\u2069]/g;

/**
 * Strips embedded http(s) URLs, newlines, control/bidi characters, collapses whitespace,
 * and truncates cleanly by Unicode code point length.
 */
export function sanitizeField(raw, maxChars) {
  if (typeof raw !== "string" || raw.length === 0) return "";
  const cleaned = raw
    .replace(LINE_OR_SPACE_CTRL_RE, " ")
    .replace(DROP_CTRL_BIDI_RE, "")
    .replace(EMBEDDED_URL_RE, " ")
    .replace(/\s+/g, " ")
    .trim();
  if (!cleaned) return "";
  const chars = [...cleaned];
  if (chars.length <= maxChars) return cleaned;
  return chars.slice(0, maxChars).join("").trim();
}

/**
 * Parses duration seconds from query parameter and clamps to 0..86400.
 */
export function sanitizeDurationSec(raw) {
  if (typeof raw !== "string") return 0;
  const trimmed = raw.trim();
  if (!/^-?\d+$/.test(trimmed)) return 0;
  const n = Number.parseInt(trimmed, 10);
  if (!Number.isFinite(n) || n <= 0) return 0;
  return Math.min(MAX_DURATION_SEC, n);
}

/**
 * Extracts and strictly sanitizes supported query fields (title, artist, album, duration, q fallback).
 */
export function parseShareParams(searchParams) {
  const title =
    sanitizeField(searchParams.get("title") || "", MAX_TITLE_CHARS) ||
    sanitizeField(searchParams.get("q") || "", MAX_TITLE_CHARS);
  const artist = sanitizeField(searchParams.get("artist") || "", MAX_ARTIST_CHARS);
  const album = sanitizeField(searchParams.get("album") || "", MAX_ALBUM_CHARS);
  const durationSec = sanitizeDurationSec(searchParams.get("duration") || "");
  return { title, artist, album, durationSec };
}

/**
 * RFC 3986 UTF-8 percent-encoding (spaces as %20, keeping only unreserved A-Z a-z 0-9 - _ . ~).
 */
export function encodeRfc3986(value) {
  return encodeURIComponent(value).replace(
    /[!'()*]/g,
    (ch) => `%${ch.charCodeAt(0).toString(16).toUpperCase()}`,
  );
}

/**
 * Builds canonical query string from sanitized share metadata (never including unknown/untrusted params).
 */
export function buildCanonicalQuery({ title, artist, album, durationSec }) {
  const parts = [`title=${encodeRfc3986(title)}`];
  if (artist) parts.push(`artist=${encodeRfc3986(artist)}`);
  if (album) parts.push(`album=${encodeRfc3986(album)}`);
  if (durationSec > 0) parts.push(`duration=${durationSec}`);
  return parts.join("&");
}

/**
 * Escapes HTML special characters for safe interpolation in text nodes and attribute values.
 */
export function escapeHtml(raw) {
  return String(raw)
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;")
    .replace(/'/g, "&#39;");
}

/**
 * Formats integer seconds as compact human duration: e.g. "45s", "1m", "1m20s", "1h02m05s".
 */
export function formatDurationSec(sec) {
  if (!Number.isFinite(sec) || sec <= 0) return "";
  const total = Math.floor(sec);
  const hours = Math.floor(total / 3600);
  const mins = Math.floor((total % 3600) / 60);
  const secs = total % 60;
  if (hours > 0) {
    const mPart = mins > 0 || secs > 0 ? `${String(mins).padStart(2, "0")}m` : "";
    const sPart = secs > 0 ? `${String(secs).padStart(2, "0")}s` : "";
    return `${hours}h${mPart}${sPart}`;
  }
  if (mins > 0) {
    return secs > 0 ? `${mins}m${String(secs).padStart(2, "0")}s` : `${mins}m`;
  }
  return `${secs}s`;
}

/**
 * Classifies User-Agent into coarse cache buckets for Android intent and WeChat hints.
 */
export function classifyUserAgent(ua) {
  const text = typeof ua === "string" ? ua : "";
  const isWeChat = /MicroMessenger/i.test(text);
  const isAndroid = /Android/i.test(text);
  const bucket = isWeChat
    ? isAndroid
      ? "wechat-android"
      : "wechat-other"
    : isAndroid
      ? "android"
      : "other";
  return { isWeChat, isAndroid, bucket };
}

/**
 * Validates configured download URL strictly against GitHub Releases (never open redirect).
 */
export function resolveDownloadUrl(configuredUrl) {
  if (typeof configuredUrl !== "string" || !configuredUrl.trim()) {
    return DEFAULT_GITHUB_RELEASES_URL;
  }
  try {
    const parsed = new URL(configuredUrl.trim());
    if (
      parsed.protocol === "https:" &&
      parsed.hostname === "github.com" &&
      !parsed.username &&
      !parsed.password &&
      parsed.pathname.startsWith("/ReiSuzunami/AsukaMujica/")
    ) {
      return parsed.toString();
    }
  } catch {
    // Fall back to default releases URL.
  }
  return DEFAULT_GITHUB_RELEASES_URL;
}

/**
 * Normalizes an optional deployment subpath (e.g. "/music/" -> "/music", "/" -> "").
 * Uses the same path-segment rules as the mobile client: allows valid names containing ".."
 * (e.g. "/label..archive") while rejecting literal/encoded dot segments ("." / "..") and bad escapes.
 */
export function normalizeBasePath(raw) {
  if (typeof raw !== "string") return "";
  const trimmed = raw.trim().replace(/^\/+|\/+$/g, "");
  if (!trimmed || /[\s?#\\]/.test(trimmed)) return "";
  const segs = trimmed.split("/");
  for (const seg of segs) {
    if (!seg || seg === "." || seg === "..") return "";
    if (/%(?![0-9a-fA-F]{2})/.test(seg)) return "";
    let decoded;
    try {
      decoded = decodeURIComponent(seg);
    } catch {
      return "";
    }
    if (decoded === "." || decoded === ".." || decoded.includes("/") || decoded.includes("\\")) {
      return "";
    }
  }
  try {
    return new URL(`https://example.invalid/${segs.join("/")}`).pathname;
  } catch {
    return "";
  }
}
