import { sanitizeField } from "./sanitize.mjs";

/**
 * The share code in every share link (docs/SHARE_SERVICE_API.md §3): unpadded RFC 4648 Base32,
 * in either case, of UTF-8 "title US artist US seconds" with " US album" after it when there is
 * one (US = U+001F). Twin of the app's shareCode / parseShareCode (src/models/share_link.asuka).
 */
export const MAX_TITLE_CHARS = 80;
export const MAX_ARTIST_CHARS = 60;
export const MAX_ALBUM_CHARS = 80;
export const MAX_DURATION_SEC = 86400;
/** Above the longest code the limits allow (every field at its limit in 4-byte characters: 1423). */
const MAX_CODE_CHARS = 1536;
const SEP = "\u001f";
const ALPHABET = "abcdefghijklmnopqrstuvwxyz234567";

function base32Encode(bytes) {
  let out = "";
  let buffer = 0;
  let bits = 0;
  for (const byte of bytes) {
    buffer = (buffer << 8) | byte;
    bits += 8;
    while (bits >= 5) {
      bits -= 5;
      out += ALPHABET[(buffer >> bits) & 31];
    }
    buffer &= (1 << bits) - 1;
  }
  return bits > 0 ? out + ALPHABET[(buffer << (5 - bits)) & 31] : out;
}

/** The bytes of a code, or null when it has other characters or a length no bytes encode to. */
function base32Decode(code) {
  if (!/^[a-z2-7]+$/i.test(code) || [1, 3, 6].includes(code.length % 8)) return null;
  const bytes = [];
  let buffer = 0;
  let bits = 0;
  for (const ch of code.toLowerCase()) {
    buffer = (buffer << 5) | ALPHABET.indexOf(ch);
    bits += 5;
    if (bits >= 8) {
      bits -= 8;
      bytes.push((buffer >> bits) & 0xff);
    }
    buffer &= (1 << bits) - 1;
  }
  return new Uint8Array(bytes);
}

function parseSeconds(raw) {
  return /^\d{1,9}$/.test(raw) ? Math.min(MAX_DURATION_SEC, Number(raw)) : 0;
}

/** The canonical (lower-case) code of already sanitized fields. */
export function buildShareCode({ title, artist = "", album = "", durationSec = 0 }) {
  const fields = [title, artist, durationSec > 0 ? String(durationSec) : ""];
  if (album) fields.push(album);
  return base32Encode(new TextEncoder().encode(fields.join(SEP)));
}

/** Sanitized { title, artist, album, durationSec }, or null for a malformed code or one without a title. */
export function parseShareCode(code) {
  if (typeof code !== "string" || code.length > MAX_CODE_CHARS) return null;
  const bytes = base32Decode(code);
  if (!bytes) return null;
  let text;
  try {
    text = new TextDecoder("utf-8", { fatal: true, ignoreBOM: true }).decode(bytes);
  } catch {
    return null;
  }
  const fields = text.split(SEP);
  if (fields.length !== 3 && fields.length !== 4) return null;
  const title = sanitizeField(fields[0], MAX_TITLE_CHARS);
  if (!title) return null;
  return {
    title,
    artist: sanitizeField(fields[1], MAX_ARTIST_CHARS),
    album: sanitizeField(fields[3] || "", MAX_ALBUM_CHARS),
    durationSec: parseSeconds(fields[2]),
  };
}
