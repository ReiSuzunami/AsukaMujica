import { resolveItunesCover } from "./cover.mjs";
import { getFaviconDarkBytes, getFaviconIcoBytes, getFaviconLightBytes } from "./favicon.mjs";
import { getMessages, resolveLocale } from "./i18n.mjs";
import { getOgDefaultPngBytes } from "./og_image.mjs";
import {
  buildSecurityHeaders,
  renderFallbackHtml,
  renderLandingHtml,
} from "./render.mjs";
import {
  classifyUserAgent,
  normalizeBasePath,
  resolveDownloadUrl,
} from "./sanitize.mjs";
import { buildShareCode, parseShareCode } from "./share_code.mjs";

const PAGE_HIT_TTL_SEC = 604800; // 7 days
const PAGE_MISS_TTL_SEC = 21600; // 6 hours
const PAGE_HIT_CACHE_CONTROL = `public, max-age=${PAGE_HIT_TTL_SEC}, s-maxage=${PAGE_HIT_TTL_SEC}`;
const PAGE_MISS_CACHE_CONTROL = `public, max-age=${PAGE_MISS_TTL_SEC}, s-maxage=${PAGE_MISS_TTL_SEC}`;

const ASSET_LINKS_JSON = JSON.stringify(
  [
    {
      relation: ["delegate_permission/common.handle_all_urls"],
      target: {
        namespace: "android_app",
        package_name: "dev.asukamujica.app",
        sha256_cert_fingerprints: [
          "80:B7:3A:99:31:E3:5D:84:EB:86:B1:68:BD:C2:61:94:4C:FF:DC:CF:5E:9F:B0:DF:E7:71:5D:A4:7D:B4:D0:A0",
        ],
      },
    },
  ],
  null,
  2,
);

function getDefaultCache(deps) {
  if (deps && "cache" in deps) return deps.cache;
  if (typeof caches !== "undefined" && caches && caches.default) return caches.default;
  return null;
}

function finalizeResponse(method, response) {
  if (method !== "HEAD") return response;
  return new Response(null, { status: response.status, headers: response.headers });
}

export function createWorkerHandler(deps = {}) {
  return {
    async fetch(request, env = {}, ctx = null) {
      const method = request.method.toUpperCase();
      if (method !== "GET" && method !== "HEAD") {
        return new Response("Method Not Allowed", {
          status: 405,
          headers: {
            Allow: "GET, HEAD",
            "Content-Type": "text/plain; charset=utf-8",
            "X-Content-Type-Options": "nosniff",
          },
        });
      }

      const url = new URL(request.url);
      const pathname = url.pathname;
      const basePath = normalizeBasePath(env?.BASE_PATH);
      const baseUrl = `${url.origin}${basePath}`;

      if (pathname === "/.well-known/assetlinks.json") {
        return finalizeResponse(
          method,
          new Response(ASSET_LINKS_JSON, {
            status: 200,
            headers: {
              "Content-Type": "application/json; charset=utf-8",
              "Cache-Control": "public, max-age=86400",
              "X-Content-Type-Options": "nosniff",
            },
          }),
        );
      }

      const relPath = basePath
        ? pathname === basePath
          ? "/"
          : pathname.startsWith(`${basePath}/`)
            ? pathname.slice(basePath.length)
            : null
        : pathname;

      if (pathname === "/favicon.ico" || relPath === "/favicon.ico") {
        return finalizeResponse(
          method,
          new Response(getFaviconIcoBytes(), {
            status: 200,
            headers: {
              "Content-Type": "image/x-icon",
              "Cache-Control": "public, max-age=31536000, immutable",
              "X-Content-Type-Options": "nosniff",
            },
          }),
        );
      }

      if (relPath === "/favicon-light.png" || relPath === "/favicon-dark.png") {
        const bytes = relPath === "/favicon-light.png" ? getFaviconLightBytes() : getFaviconDarkBytes();
        return finalizeResponse(
          method,
          new Response(bytes, {
            status: 200,
            headers: {
              "Content-Type": "image/png",
              "Cache-Control": "public, max-age=31536000, immutable",
              "X-Content-Type-Options": "nosniff",
            },
          }),
        );
      }

      if (relPath === "/og-default.png") {
        return finalizeResponse(
          method,
          new Response(getOgDefaultPngBytes(), {
            status: 200,
            headers: {
              "Content-Type": "image/png",
              "Cache-Control": "public, max-age=31536000, immutable",
              "X-Content-Type-Options": "nosniff",
            },
          }),
        );
      }

      const downloadUrl = resolveDownloadUrl(env?.GITHUB_RELEASES_URL);
      const acceptLanguage = request.headers.get("Accept-Language") || "";
      const queryLang = url.searchParams.get("lang") || "";

      if (relPath === "/" || relPath === "") {
        const homeLocale = resolveLocale({ queryLang, acceptLanguage });
        const html = renderFallbackHtml({
          baseUrl,
          downloadUrl,
          message: getMessages(homeLocale).homeMessage,
          locale: homeLocale,
        });
        const headers = await buildSecurityHeaders("public, max-age=3600");
        return finalizeResponse(method, new Response(html, { status: 200, headers }));
      }

      // /s/<code>, in either case: a lyric card's QR code writes it in capitals.
      const route = relPath ? /^\/s(?:\/([^/]*))?\/?$/i.exec(relPath) : null;
      if (!route) {
        return finalizeResponse(
          method,
          new Response("Not Found", {
            status: 404,
            headers: {
              "Content-Type": "text/plain; charset=utf-8",
              "X-Content-Type-Options": "nosniff",
              "X-Robots-Tag": "noindex, nofollow",
            },
          }),
        );
      }

      const meta = parseShareCode(route[1] || "");
      const locale = resolveLocale({ queryLang, acceptLanguage, ...meta });
      if (!meta) {
        const html = renderFallbackHtml({
          baseUrl,
          downloadUrl,
          message: getMessages(locale).badLinkMessage,
          locale,
        });
        const headers = await buildSecurityHeaders("no-store");
        return finalizeResponse(method, new Response(html, { status: 400, headers }));
      }

      const code = buildShareCode(meta);
      const canonicalSelfUrl = `${baseUrl}/s/${code}`;
      const ua = classifyUserAgent(request.headers.get("User-Agent") || "");
      const coverEnabled = String(env?.ENABLE_ITUNES_COVER || "false").toLowerCase() === "true";
      const cache = getDefaultCache(deps);

      // Layer 1: HTML response cache keyed on same-zone origin + base path + locale + UA bucket + share code + cover toggle + download URL.
      const pageCacheUrl = `${url.origin}/__cache/page/v12/${encodeURIComponent(basePath || "/")}/${locale}/${ua.bucket}/${code}?cover=${coverEnabled ? "1" : "0"}&dl=${encodeURIComponent(downloadUrl)}`;
      const pageCacheReq = new Request(pageCacheUrl, { method: "GET" });

      if (cache && typeof cache.match === "function") {
        const cachedPage = await cache.match(pageCacheReq);
        if (cachedPage) {
          return finalizeResponse(method, cachedPage);
        }
      }

      // Layer 2: optional catalog cover lookup cached by sha256(norm(title)|norm(artist)|norm(album)).
      let coverUrl = null;
      let transientCoverError = false;
      let coverStatus = "disabled";
      if (coverEnabled) {
        const coverResult = await resolveItunesCover(meta, {
          cache,
          cacheOrigin: url.origin,
          fetchFn: deps.fetchFn || null,
          ctx,
          timeoutMs: deps.timeoutMs,
          spotifyClientId: String(env?.SPOTIFY_CLIENT_ID || "").trim(),
          spotifyClientSecret: String(env?.SPOTIFY_CLIENT_SECRET || "").trim(),
        });
        coverUrl = coverResult.coverUrl;
        transientCoverError = coverResult.transientError;
        coverStatus = coverResult.status || "miss";
      }

      const html = renderLandingHtml({
        ...meta,
        code,
        canonicalSelfUrl,
        baseUrl,
        coverUrl,
        isAndroid: ua.isAndroid,
        isWeChat: ua.isWeChat,
        downloadUrl,
        locale,
      });

      const cacheControl = transientCoverError
        ? "no-store"
        : coverEnabled && !coverUrl
          ? PAGE_MISS_CACHE_CONTROL
          : PAGE_HIT_CACHE_CONTROL;
      const headers = await buildSecurityHeaders(cacheControl);
      headers["X-Share-Cover"] = coverStatus;
      const response = new Response(html, { status: 200, headers });

      if (!transientCoverError && cache && typeof cache.put === "function") {
        const putOp = cache.put(pageCacheReq, response.clone());
        if (ctx && typeof ctx.waitUntil === "function") {
          ctx.waitUntil(putOp);
        } else {
          await putOp;
        }
      }

      return finalizeResponse(method, response);
    },
  };
}

export default createWorkerHandler();
