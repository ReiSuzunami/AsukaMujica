import { buildOgCopy, getMessages } from "./i18n.mjs";
import { encodeRfc3986, escapeHtml } from "./sanitize.mjs";
import { BRAND_WORDMARK_SVG } from "./wordmark.mjs";

const COPY_SCRIPT =
  '(function(){function checkHash(){var n=document.getElementById("not-installed-banner");if(n)n.hidden=location.hash!=="#not-installed"}checkHash();window.addEventListener("hashchange",checkHash);var b=document.getElementById("copy-btn");if(!b)return;b.addEventListener("click",function(){var u=b.getAttribute("data-url")||location.href;if(navigator.clipboard&&navigator.clipboard.writeText){navigator.clipboard.writeText(u).then(done,fallback)}else{fallback()}function done(){var t=b.getAttribute("data-copied");if(t)b.textContent=t}function fallback(){var i=document.createElement("textarea");i.value=u;i.style.position="fixed";i.style.opacity="0";document.body.appendChild(i);i.select();try{document.execCommand("copy");done()}catch(_){}document.body.removeChild(i)}})})();';

let cachedScriptHashPromise = null;

async function getCopyScriptCspHash() {
  if (!cachedScriptHashPromise) {
    cachedScriptHashPromise = crypto.subtle
      .digest("SHA-256", new TextEncoder().encode(COPY_SCRIPT))
      .then((buf) => {
        const bytes = new Uint8Array(buf);
        let bin = "";
        for (let i = 0; i < bytes.length; i += 1) bin += String.fromCharCode(bytes[i]);
        return `'sha256-${btoa(bin)}'`;
      });
  }
  return cachedScriptHashPromise;
}

export async function buildSecurityHeaders(cacheControl) {
  const scriptHash = await getCopyScriptCspHash();
  return {
    "Content-Type": "text/html; charset=utf-8",
    "Cache-Control": cacheControl,
    Vary: "User-Agent, Accept-Language",
    "X-Robots-Tag": "noindex, nofollow",
    "X-Content-Type-Options": "nosniff",
    "Referrer-Policy": "no-referrer",
    "Content-Security-Policy": [
      "default-src 'none'",
      "img-src 'self' https://*.dzcdn.net https://*.mzstatic.com https://i.scdn.co",
      "style-src 'unsafe-inline'",
      `script-src ${scriptHash}`,
      "base-uri 'none'",
      "form-action 'none'",
      "frame-ancestors 'none'",
    ].join("; "),
  };
}

export function buildOpenAppHref({ canonicalQuery, canonicalSelfUrl, isAndroid }) {
  if (isAndroid) {
    const fallbackUrl = `${canonicalSelfUrl}#not-installed`;
    return `intent://share?${canonicalQuery}#Intent;scheme=asuka-mujica;package=dev.asukamujica.app;S.browser_fallback_url=${encodeRfc3986(fallbackUrl)};end`;
  }
  return `asuka-mujica://share?${canonicalQuery}`;
}

const PAGE_CSS = `:root{color-scheme:light dark;--bg:#f6f5f9;--card:#ffffff;--ink:#1b1a22;--muted:#5e5a6b;--accent:#d92646;--brand-dot:#d92646;--accent-ink:#ffffff;--secondary:#ece8f2;--secondary-ink:#242031;--border:rgba(27,26,34,.08);--banner:#fff3d6;--banner-ink:#6b4600}
@media(prefers-color-scheme:dark){:root{--bg:#121118;--card:#1c1a24;--ink:#f4f2fa;--muted:#a9a3b8;--accent:#ff4d6d;--brand-dot:#ff4d6d;--accent-ink:#1a060b;--secondary:#2a2736;--secondary-ink:#ece8f6;--border:rgba(255,255,255,.09);--banner:#332610;--banner-ink:#ffd98a}}
*{box-sizing:border-box}body{margin:0;min-height:100vh;display:flex;align-items:center;justify-content:center;padding:20px;font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,"PingFang SC","Noto Sans CJK SC",sans-serif;background:var(--bg);color:var(--ink)}
main{width:100%;max-width:420px;background:var(--card);border:1px solid var(--border);border-radius:24px;padding:24px;box-shadow:0 16px 40px rgba(0,0,0,.08);text-align:center}
.brand{display:flex;align-items:center;justify-content:center;margin:0 0 16px;color:var(--ink)}.brand-svg{height:30px;width:auto;display:block}
.wechat{margin:0 0 16px;padding:10px 14px;border-radius:14px;background:var(--banner);color:var(--banner-ink);font-size:13px;line-height:1.45;font-weight:600}
.cover{width:220px;height:220px;border-radius:18px;object-fit:cover;display:block;margin:0 auto 18px;background:var(--secondary);border:1px solid var(--border)}
h1{margin:0;font-size:22px;line-height:1.3;word-break:break-word}.artist{margin:8px 0 0;font-size:15px;color:var(--muted);word-break:break-word}
.meta{margin:10px 0 0;font-size:13px;color:var(--muted);display:flex;flex-wrap:wrap;justify-content:center;align-items:center;gap:6px}
.chip{display:inline-flex;align-items:center;justify-content:center;height:26px;padding:0 11px;line-height:1;border-radius:999px;background:var(--secondary);color:var(--secondary-ink);font-variant-numeric:tabular-nums}
.actions{margin-top:22px;display:flex;flex-direction:column;gap:10px}
.btn{display:inline-flex;align-items:center;justify-content:center;height:46px;padding:0 18px;border-radius:999px;font-size:15px;font-weight:600;text-decoration:none;border:0;cursor:pointer;font-family:inherit;white-space:nowrap}
.btn-primary{background:var(--accent);color:var(--accent-ink)}.btn-secondary{background:var(--secondary);color:var(--secondary-ink)}
.sub-actions{display:grid;grid-template-columns:1fr 1fr;gap:10px}.sub-actions .btn{font-size:14px;padding:0 14px}
.foot{margin:18px 0 0;font-size:12px;color:var(--muted);line-height:1.5}`;

function buildFaviconLinks(effectiveBase) {
  const b = escapeHtml(effectiveBase);
  return [
    `<meta name="theme-color" content="#f6f5f9" media="(prefers-color-scheme: light)">`,
    `<meta name="theme-color" content="#121118" media="(prefers-color-scheme: dark)">`,
    `<link rel="icon" type="image/png" href="${b}/favicon-light.png" media="(prefers-color-scheme: light)">`,
    `<link rel="icon" type="image/png" href="${b}/favicon-dark.png" media="(prefers-color-scheme: dark)">`,
    `<link rel="icon" href="${b}/favicon.ico" sizes="any">`,
    `<link rel="apple-touch-icon" href="${b}/og-default.png">`,
  ].join("\n");
}

export function renderLandingHtml({
  title,
  artist,
  album,
  durationSec,
  canonicalQuery,
  canonicalSelfUrl,
  baseUrl,
  origin,
  coverUrl,
  isAndroid,
  isWeChat,
  downloadUrl,
  locale = "zh-CN",
}) {
  const t = getMessages(locale);
  const effectiveBase = baseUrl || origin || "";
  const { ogTitle, ogDesc, durationLabel, distinctAlbum } = buildOgCopy(locale, {
    title,
    artist,
    album,
    durationSec,
  });
  const ogImage = coverUrl || `${effectiveBase}/og-default.png`;
  const openHref = buildOpenAppHref({ canonicalQuery, canonicalSelfUrl, isAndroid });

  const metaChips = [
    distinctAlbum ? `<span class="chip">${escapeHtml(distinctAlbum)}</span>` : "",
    durationLabel ? `<span class="chip">${escapeHtml(durationLabel)}</span>` : "",
  ]
    .filter(Boolean)
    .join("");

  const wechatBanner = isWeChat
    ? `<div class="wechat" role="status">${escapeHtml(t.wechatBanner)}</div>`
    : "";

  return `<!doctype html>
<html lang="${escapeHtml(t.htmlLang)}">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<meta name="robots" content="noindex,nofollow">
<title>${escapeHtml(ogTitle)}</title>
${buildFaviconLinks(effectiveBase)}
<meta property="og:type" content="music.song">
<meta property="og:site_name" content="Asuka Mujica">
<meta property="og:title" content="${escapeHtml(ogTitle)}">
<meta property="og:description" content="${escapeHtml(ogDesc)}">
<meta property="og:image" content="${escapeHtml(ogImage)}">
<meta property="og:url" content="${escapeHtml(canonicalSelfUrl)}">
<meta name="twitter:card" content="summary">
<meta name="twitter:title" content="${escapeHtml(ogTitle)}">
<meta name="twitter:description" content="${escapeHtml(ogDesc)}">
<meta name="twitter:image" content="${escapeHtml(ogImage)}">
<style>${PAGE_CSS}</style>
</head>
<body>
<main>
<div class="brand">${BRAND_WORDMARK_SVG}</div>
${wechatBanner}
<div id="not-installed-banner" class="wechat" role="status" hidden>${escapeHtml(t.notInstalledBanner)}</div>
<img class="cover" src="${escapeHtml(ogImage)}" alt="${escapeHtml(title)}" width="220" height="220" referrerpolicy="no-referrer">
<h1>${escapeHtml(title)}</h1>
${artist ? `<p class="artist">${escapeHtml(artist)}</p>` : ""}
${metaChips ? `<div class="meta">${metaChips}</div>` : ""}
<div class="actions">
<a class="btn btn-primary" href="${escapeHtml(openHref)}">${escapeHtml(t.openAppCta)}</a>
<div class="sub-actions">
<button type="button" id="copy-btn" class="btn btn-secondary" data-url="${escapeHtml(canonicalSelfUrl)}" data-copied="${escapeHtml(t.copiedLink)}">${escapeHtml(t.copyLink)}</button>
<a class="btn btn-secondary" href="${escapeHtml(downloadUrl)}" rel="noopener noreferrer">${escapeHtml(t.downloadShort)}</a>
</div>
</div>
<p class="foot">${escapeHtml(t.footerHint)}</p>
</main>
<script>${COPY_SCRIPT}</script>
</body>
</html>`;
}

export function renderFallbackHtml({ baseUrl, origin, downloadUrl, message, locale = "zh-CN" }) {
  const t = getMessages(locale);
  const effectiveBase = baseUrl || origin || "";
  const ogImage = `${effectiveBase}/og-default.png`;
  return `<!doctype html>
<html lang="${escapeHtml(t.htmlLang)}">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<meta name="robots" content="noindex,nofollow">
<title>Asuka Mujica</title>
${buildFaviconLinks(effectiveBase)}
<meta property="og:title" content="Asuka Mujica">
<meta property="og:image" content="${escapeHtml(ogImage)}">
<style>${PAGE_CSS}</style>
</head>
<body>
<main>
<div class="brand">${BRAND_WORDMARK_SVG}</div>
<img class="cover" src="${escapeHtml(ogImage)}" alt="Asuka Mujica" width="220" height="220" referrerpolicy="no-referrer">
<h1>Asuka Mujica</h1>
<p class="artist">${escapeHtml(message)}</p>
<div class="actions">
<a class="btn btn-primary" href="${escapeHtml(downloadUrl)}" rel="noopener noreferrer">${escapeHtml(t.downloadApp)}</a>
</div>
</main>
</body>
</html>`;
}
