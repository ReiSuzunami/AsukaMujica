const COVER_HIT_TTL_SEC = 604800; // 7 days
const COVER_MISS_TTL_SEC = 21600; // 6 hours
const DEFAULT_TOTAL_TIMEOUT_MS = 3000;
const CJK_OR_KANA_RE = /[\u3040-\u30FF\u4E00-\u9FFF]/;
const NON_LATIN_SCRIPT_RE = /[^\u0000-\u024F\s\d\p{P}\p{S}]/u;
const MZSTATIC_HOST_RE =
  /^[a-z0-9](?:[a-z0-9-]*[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]*[a-z0-9])?)*\.mzstatic\.com$/i;
const DZCDN_HOST_RE =
  /^[a-z0-9](?:[a-z0-9-]*[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]*[a-z0-9])?)*\.dzcdn\.net$/i;
const SCDN_HOST_RE = /^i\.scdn\.co$/i;

let cachedSpotifyToken = { key: "", token: "", expiresAt: 0 };

/**
 * Normalizes text for cover cache keys and catalog candidate matching:
 * NFKC, Katakana -> Hiragana, lowercase, keeping Unicode letters and numbers.
 */
export function normMeta(raw) {
  if (typeof raw !== "string") return "";
  let out = "";
  for (const ch of raw.normalize("NFKC").toLowerCase()) {
    const cp = ch.codePointAt(0);
    if (cp >= 0x30a1 && cp <= 0x30f6) {
      out += String.fromCodePoint(cp - 0x60);
    } else if (/[\p{L}\p{N}]/u.test(ch)) {
      out += ch;
    }
  }
  return out;
}

/**
 * Computes deterministic same-zone virtual cache URL (Cloudflare caches.default
 * scopes entries to the Worker's own zone origin):
 * <origin>/__cache/cover/v2/<sha256(norm(title)|norm(artist)|norm(album)|durKey)>
 * Includes duration when album is absent so distinct recordings do not share one cover entry.
 */
export async function computeCoverCacheUrl(
  title,
  artist,
  album,
  cacheOrigin = "https://share.asuka-mujica.rei.ci",
  durationSec = 0,
) {
  const albNorm = normMeta(album);
  const durKey = !albNorm && Number.isFinite(durationSec) && durationSec > 0 ? String(Math.round(durationSec)) : "";
  const input = `${normMeta(title)}|${normMeta(artist)}|${albNorm}|${durKey}`;
  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(input));
  const hex = Array.from(new Uint8Array(digest), (b) => b.toString(16).padStart(2, "0")).join("");
  return `${cacheOrigin.replace(/\/+$/, "")}/__cache/cover/v2/${hex}`;
}

/**
 * Accepts only trusted licensed-catalog cover URLs:
 * - https://*.dzcdn.net/ (Deezer)
 * - https://*.mzstatic.com/ (iTunes, upgrading 100x100bb / 60x60bb -> 600x600bb)
 * - https://i.scdn.co/ (optional Spotify Client Credentials catalog)
 */
export function validateAndUpgradeArtworkUrl(rawUrl) {
  if (typeof rawUrl !== "string" || !rawUrl.trim()) return null;
  let parsed;
  try {
    parsed = new URL(rawUrl.trim());
  } catch {
    return null;
  }
  if (parsed.protocol !== "https:") return null;
  if (parsed.username || parsed.password || parsed.port) return null;
  if (MZSTATIC_HOST_RE.test(parsed.hostname)) {
    parsed.pathname = parsed.pathname.replace(/\/(?:100x100|60x60)bb(?=\.[a-z0-9]+$)/i, "/600x600bb");
    return parsed.toString();
  }
  if (DZCDN_HOST_RE.test(parsed.hostname) || SCDN_HOST_RE.test(parsed.hostname)) {
    return parsed.toString();
  }
  return null;
}

function fieldMatchScore(targetNorm, candNorm) {
  if (!targetNorm || !candNorm) return 0;
  if (targetNorm === candNorm) return 1.0;
  if (candNorm.startsWith(targetNorm) || targetNorm.startsWith(candNorm)) return 0.85;
  if (candNorm.includes(targetNorm) || targetNorm.includes(candNorm)) return 0.7;
  return 0;
}

function hasScriptDifference(aRaw, bRaw) {
  if (!aRaw || !bRaw) return false;
  return NON_LATIN_SCRIPT_RE.test(aRaw) !== NON_LATIN_SCRIPT_RE.test(bRaw);
}

/**
 * Selects the best catalog result prioritizing album match and duration proximity (<= 5s),
 * supporting genuine cross-script artist/title variants (e.g. "影色舞" -> "SilhouetteDance",
 * "周杰伦" -> "Jay Chou") while rejecting unrelated same-script results.
 */
export function pickBestItunesCover(results, { title, artist, album, durationSec }) {
  if (!Array.isArray(results) || results.length === 0) return null;
  const tNorm = normMeta(title);
  if (!tNorm) return null;
  const aNorm = normMeta(artist);
  const albNorm = normMeta(album);
  const targetMs = durationSec > 0 ? durationSec * 1000 : 0;

  let bestUrl = null;
  let bestScore = -Infinity;

  for (const item of results) {
    if (!item || typeof item !== "object") continue;
    const artUrl = validateAndUpgradeArtworkUrl(item.artworkUrl100 || item.artworkUrl60 || "");
    if (!artUrl) continue;

    const rawCandTitle = item.trackName || "";
    const candTitle = normMeta(rawCandTitle);
    const titleScore = fieldMatchScore(tNorm, candTitle);
    const rawCandArtist = item.artistName || "";
    const candArtist = normMeta(rawCandArtist);
    const artistScore = aNorm ? fieldMatchScore(aNorm, candArtist) : 0;
    const candAlbum = normMeta(item.collectionName || "");
    const albumScore = albNorm ? fieldMatchScore(albNorm, candAlbum) : 0;

    let durScore = 0;
    let durClose = false;
    let durTight = false;
    if (targetMs > 0 && Number.isFinite(item.trackTimeMillis) && item.trackTimeMillis > 0) {
      const diff = Math.abs(item.trackTimeMillis - targetMs);
      if (diff <= 3000) {
        durScore = 2.2;
        durClose = true;
        durTight = true;
      } else if (diff <= 5000) {
        durScore = 2.0;
        durClose = true;
      } else if (diff <= 10000) {
        durScore = 0.8;
      } else if (diff > 30000) {
        durScore = -0.6;
      }
    }

    // Standard match requires titleScore >= 0.7; allow translated title only across different scripts
    // when artist matches strictly + tight duration or album match.
    const titleCrossScript = Boolean(tNorm && candTitle) && hasScriptDifference(title, rawCandTitle);
    const crossScriptTitleOk =
      titleScore === 0 && titleCrossScript && aNorm && artistScore >= 0.85 && (durTight || albumScore >= 0.85);
    if (titleScore < 0.7 && !crossScriptTitleOk) continue;

    // Allow cross-script artist names (e.g. "周杰伦" -> "Jay Chou") only across different scripts
    // with strong title + album or duration corroboration (never by result count alone).
    if (aNorm && artistScore === 0) {
      const artistCrossScript = Boolean(candArtist) && hasScriptDifference(artist, rawCandArtist);
      const corroborated = artistCrossScript && titleScore >= 0.85 && (albumScore >= 0.7 || durClose);
      if (!corroborated) continue;
    }

    const total = titleScore * 2.0 + artistScore * 1.5 + albumScore * 3.0 + durScore;
    if (total > bestScore) {
      bestScore = total;
      bestUrl = artUrl;
    }
  }

  return bestUrl;
}

function mapDeezerResults(items) {
  if (!Array.isArray(items)) return [];
  return items
    .filter((item) => item && typeof item === "object")
    .map((item) => ({
      trackName: item.title || "",
      artistName: item.artist?.name || "",
      collectionName: item.album?.title || "",
      trackTimeMillis: Number.isFinite(item.duration) ? item.duration * 1000 : 0,
      artworkUrl100: item.album?.cover_big || item.album?.cover_xl || item.album?.cover_medium || "",
    }));
}

function mapSpotifyResults(items) {
  if (!Array.isArray(items)) return [];
  return items
    .filter((item) => item && typeof item === "object")
    .map((item) => {
      const imgs = Array.isArray(item.album?.images) ? item.album.images : [];
      const bestImg = imgs.find((i) => i?.width >= 500 && i?.width <= 800) || imgs[0];
      return {
        trackName: item.name || "",
        artistName: Array.isArray(item.artists) ? item.artists.map((a) => a?.name || "").join(" ") : "",
        collectionName: item.album?.name || "",
        trackTimeMillis: Number.isFinite(item.duration_ms) ? item.duration_ms : 0,
        artworkUrl100: bestImg?.url || "",
      };
    });
}

async function fetchJsonWithDeadline(apiUrl, fetchFn, deadlineMs, extraHeaders = {}, options = {}) {
  const remaining = deadlineMs - Date.now();
  if (remaining <= 0) {
    return { ok: false, transientError: true, status: "timeout", data: null };
  }
  const controller = new AbortController();
  let timer;
  const timeoutPromise = new Promise((_, reject) => {
    timer = setTimeout(() => {
      controller.abort();
      const err = new Error("Cover lookup timeout");
      err.name = "AbortError";
      reject(err);
    }, remaining);
  });

  try {
    const init = {
      method: options.method || "GET",
      headers: {
        Accept: "application/json",
        "User-Agent": "Mozilla/5.0 (compatible; AsukaMujicaShare/1.0)",
        ...extraHeaders,
      },
      body: options.body,
      signal: controller.signal,
    };
    const res = await Promise.race([
      fetchFn ? fetchFn(apiUrl, init) : fetch(apiUrl, init),
      timeoutPromise,
    ]);
    if (res.status === 429 || res.status >= 500 || !res.ok) {
      return { ok: false, transientError: true, status: String(res.status), data: null };
    }
    const data = await Promise.race([res.json(), timeoutPromise]);
    if (!data || typeof data !== "object") {
      return { ok: false, transientError: true, status: "invalid-json", data: null };
    }
    if (options.provider === "deezer") {
      if (data.error) {
        return {
          ok: false,
          transientError: true,
          status: `deezer-${data.error.code || "err"}`,
          data: null,
        };
      }
      if (!Array.isArray(data.data)) {
        return { ok: false, transientError: true, status: "deezer-shape", data: null };
      }
    } else if (options.provider === "itunes") {
      if (!Array.isArray(data.results)) {
        return { ok: false, transientError: true, status: "itunes-shape", data: null };
      }
    } else if (options.provider === "spotify") {
      if (!Array.isArray(data.tracks?.items)) {
        return { ok: false, transientError: true, status: "spotify-shape", data: null };
      }
    }
    return { ok: true, transientError: false, status: "200", data };
  } catch (err) {
    const isTimeout = err?.name === "AbortError" || controller.signal.aborted;
    return {
      ok: false,
      transientError: true,
      status: isTimeout ? "timeout" : "error",
      data: null,
    };
  } finally {
    clearTimeout(timer);
  }
}

async function getSpotifyAccessToken(clientId, clientSecret, fetchFn, deadlineMs) {
  const cacheKey = `${clientId}:${clientSecret.length}`;
  if (cachedSpotifyToken.key === cacheKey && cachedSpotifyToken.token && Date.now() < cachedSpotifyToken.expiresAt) {
    return { token: cachedSpotifyToken.token, transientError: false, status: "200" };
  }
  const creds = btoa(`${clientId}:${clientSecret}`);
  const tokenRes = await fetchJsonWithDeadline(
    "https://accounts.spotify.com/api/token",
    fetchFn,
    deadlineMs,
    {
      Authorization: `Basic ${creds}`,
      "Content-Type": "application/x-www-form-urlencoded",
    },
    { method: "POST", body: "grant_type=client_credentials" },
  );
  if (!tokenRes.ok || !tokenRes.data?.access_token) {
    return { token: null, transientError: true, status: tokenRes.status || "token" };
  }
  const ttlMs = Math.max(60, Number(tokenRes.data.expires_in || 3600) - 120) * 1000;
  cachedSpotifyToken = { key: cacheKey, token: tokenRes.data.access_token, expiresAt: Date.now() + ttlMs };
  return { token: tokenRes.data.access_token, transientError: false, status: "200" };
}

async function writeCoverCache(cache, cacheReq, coverUrl, ttlSec, ctx) {
  if (!cache || typeof cache.put !== "function") return;
  const resp = new Response(JSON.stringify({ coverUrl }), {
    status: 200,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "Cache-Control": `public, max-age=${ttlSec}`,
    },
  });
  const op = cache.put(cacheReq, resp);
  if (ctx && typeof ctx.waitUntil === "function") {
    ctx.waitUntil(op);
  } else {
    await op;
  }
}

/**
 * Resolves cover artwork from licensed public catalogs under one shared deadline
 * with Layer-2 caches.default caching:
 * 1. Optional Spotify Client Credentials (when SPOTIFY_CLIENT_ID + SPOTIFY_CLIENT_SECRET are set)
 * 2. Deezer public catalog + iTunes Search API queried in parallel (Deezer prioritized over iTunes)
 *
 * Hit cached 7 days; confirmed miss (zero transient errors across queried tiers) cached 6 hours;
 * any transient failure with no cover hit returns transientError: true and skips caching.
 */
export async function resolveItunesCover(
  { title, artist, album, durationSec },
  {
    cache,
    cacheOrigin = "https://share.asuka-mujica.rei.ci",
    fetchFn = null,
    ctx = null,
    timeoutMs = DEFAULT_TOTAL_TIMEOUT_MS,
    spotifyClientId = "",
    spotifyClientSecret = "",
  } = {},
) {
  const cacheUrl = await computeCoverCacheUrl(title, artist, album, cacheOrigin, durationSec);
  const cacheReq = new Request(cacheUrl, { method: "GET" });

  if (cache && typeof cache.match === "function") {
    const cached = await cache.match(cacheReq);
    if (cached) {
      try {
        const payload = await cached.json();
        const safeUrl = payload?.coverUrl ? validateAndUpgradeArtworkUrl(payload.coverUrl) : null;
        return {
          coverUrl: safeUrl,
          cacheUrl,
          fromCache: true,
          transientError: false,
          status: safeUrl ? "cache-hit" : "cache-miss",
        };
      } catch {
        // Ignore corrupted cache entry and re-query.
      }
    }
  }

  const term = [title, artist].filter(Boolean).join(" ").trim();
  if (!term) {
    return { coverUrl: null, cacheUrl, fromCache: false, transientError: false, status: "empty" };
  }

  const budgetMs = Number.isFinite(timeoutMs) && timeoutMs > 0 ? timeoutMs : DEFAULT_TOTAL_TIMEOUT_MS;
  const deadlineMs = Date.now() + budgetMs;
  let anyTransientError = false;
  let lastErrorStatus = "error";

  // Launch all configured tiers in parallel under one shared deadline so a slow/hanging
  // Spotify token or search request never starves healthy Deezer / iTunes catalogs.
  const spotifyPromise =
    spotifyClientId && spotifyClientSecret
      ? (async () => {
          const tok = await getSpotifyAccessToken(spotifyClientId, spotifyClientSecret, fetchFn, deadlineMs);
          if (!tok.token) {
            return { ok: false, transientError: Boolean(tok.transientError), status: tok.status || "token", data: null };
          }
          const spUrl = `https://api.spotify.com/v1/search?type=track&limit=10&q=${encodeURIComponent(term)}`;
          return fetchJsonWithDeadline(
            spUrl,
            fetchFn,
            deadlineMs,
            { Authorization: `Bearer ${tok.token}` },
            { provider: "spotify" },
          );
        })()
      : Promise.resolve(null);

  const deezerUrl = `https://api.deezer.com/search?limit=10&q=${encodeURIComponent(term)}`;
  const hasCjk = CJK_OR_KANA_RE.test(`${title} ${artist} ${album}`);
  const countryParam = hasCjk ? "&country=jp" : "";
  const itunesUrl = `https://itunes.apple.com/search?media=music&entity=song&limit=10${countryParam}&term=${encodeURIComponent(term)}`;

  const [spotifyRes, deezerRes, itunesRes] = await Promise.all([
    spotifyPromise,
    fetchJsonWithDeadline(deezerUrl, fetchFn, deadlineMs, {}, { provider: "deezer" }),
    fetchJsonWithDeadline(itunesUrl, fetchFn, deadlineMs, {}, { provider: "itunes" }),
  ]);

  // Pick highest-priority hit: Spotify > Deezer > iTunes.
  if (spotifyRes) {
    if (spotifyRes.ok) {
      const spCover = pickBestItunesCover(mapSpotifyResults(spotifyRes.data.tracks.items), {
        title,
        artist,
        album,
        durationSec,
      });
      if (spCover) {
        await writeCoverCache(cache, cacheReq, spCover, COVER_HIT_TTL_SEC, ctx);
        return { coverUrl: spCover, cacheUrl, fromCache: false, transientError: false, status: "spotify-hit" };
      }
    } else if (spotifyRes.transientError) {
      anyTransientError = true;
      lastErrorStatus = spotifyRes.status;
    }
  }

  if (deezerRes.ok) {
    const dzCover = pickBestItunesCover(mapDeezerResults(deezerRes.data.data), {
      title,
      artist,
      album,
      durationSec,
    });
    if (dzCover) {
      await writeCoverCache(cache, cacheReq, dzCover, COVER_HIT_TTL_SEC, ctx);
      return { coverUrl: dzCover, cacheUrl, fromCache: false, transientError: false, status: "deezer-hit" };
    }
  } else {
    anyTransientError = true;
    lastErrorStatus = deezerRes.status;
  }

  if (itunesRes.ok) {
    const itCover = pickBestItunesCover(itunesRes.data.results, { title, artist, album, durationSec });
    if (itCover) {
      await writeCoverCache(cache, cacheReq, itCover, COVER_HIT_TTL_SEC, ctx);
      return { coverUrl: itCover, cacheUrl, fromCache: false, transientError: false, status: "itunes-hit" };
    }
  } else {
    anyTransientError = true;
    lastErrorStatus = itunesRes.status;
  }

  // Never cache a miss when any upstream catalog suffered a transient failure (429 / 5xx / timeout / quota).
  if (anyTransientError) {
    return {
      coverUrl: null,
      cacheUrl,
      fromCache: false,
      transientError: true,
      status: `upstream-${lastErrorStatus}`,
    };
  }

  await writeCoverCache(cache, cacheReq, null, COVER_MISS_TTL_SEC, ctx);
  return { coverUrl: null, cacheUrl, fromCache: false, transientError: false, status: "miss" };
}
