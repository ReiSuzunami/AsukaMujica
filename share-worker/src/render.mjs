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

export function buildOpenAppHref({ code, canonicalSelfUrl, isAndroid }) {
  if (isAndroid) {
    const fallbackUrl = `${canonicalSelfUrl}#not-installed`;
    return `intent://share/${code}#Intent;scheme=asuka-mujica;package=dev.asukamujica.app;S.browser_fallback_url=${encodeRfc3986(fallbackUrl)};end`;
  }
  return `asuka-mujica://share/${code}`;
}

const PAGE_CSS = `:root{color-scheme:light dark;--bg:#f6f5f9;--ink:#1b1a22;--muted:#524e5e;--accent:#d92646;--brand-dot:#d92646;--accent-ink:#ffffff;--secondary:#ece8f2;--secondary-ink:#242031;--banner:#fff3d6;--banner-ink:#6b4600;--tint:.18}
@media(prefers-color-scheme:dark){:root{--bg:#121118;--ink:#f4f2fa;--muted:#bab4c8;--accent:#ff4d6d;--brand-dot:#ff4d6d;--accent-ink:#1a060b;--secondary:#2a2736;--secondary-ink:#ece8f6;--banner:#332610;--banner-ink:#ffd98a;--tint:.2}}
*{box-sizing:border-box}body{margin:0;min-height:100vh;min-height:100svh;display:flex;justify-content:center;font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,"PingFang SC","Noto Sans CJK SC",sans-serif;background:var(--bg);color:var(--ink)}
.backdrop{position:fixed;inset:0;z-index:-1;overflow:hidden}.backdrop img{position:absolute;inset:-15%;width:130%;height:130%;object-fit:cover;filter:blur(56px) saturate(1.8);opacity:var(--tint)}
main{width:100%;max-width:440px;padding:24px;display:flex;flex-direction:column}
.brand-svg{height:26px;width:auto;display:block}
.notice{margin:20px 0 0;padding:12px 16px;border-radius:14px;background:var(--banner);color:var(--banner-ink);font-size:13px;line-height:1.5;font-weight:600}
.track{margin:auto 0;padding:24px 0}
.cover{width:min(100%,46vh);width:min(100%,46svh);height:auto;aspect-ratio:1;border-radius:20px;object-fit:cover;display:block;background:var(--secondary);box-shadow:0 18px 44px rgba(0,0,0,.18)}
.info{margin-top:28px;min-width:0}
h1{margin:0;font-size:28px;line-height:1.25;letter-spacing:-.01em;overflow-wrap:anywhere}.artist{margin:6px 0 0;font-size:17px;line-height:1.4;color:var(--muted);overflow-wrap:anywhere}
.byline{display:flex;justify-content:space-between;align-items:baseline;gap:24px}.byline p{min-width:0}.album,.time{font-size:14px;line-height:1.4;color:var(--muted)}.album{margin:6px 0 0;overflow-wrap:anywhere}.time{flex:none;margin-top:6px;font-variant-numeric:tabular-nums}
.actions{margin-top:28px;display:flex;flex-direction:column;gap:12px}
.btn{display:inline-flex;align-items:center;justify-content:center;min-height:52px;padding:0 20px;border-radius:999px;font-size:16px;font-weight:600;text-decoration:none;border:0;cursor:pointer;font-family:inherit;white-space:nowrap}
.btn-primary{background:var(--accent);color:var(--accent-ink)}
.sub-actions{display:flex;justify-content:space-between;gap:12px}.link{min-height:44px;padding:0;background:none;color:var(--ink);font-size:15px}
.btn:focus-visible{outline:2px solid var(--accent);outline-offset:3px}
@media(max-height:720px){main{padding:20px 24px}.track{padding:20px 0}.cover{width:min(100%,30vh);width:min(100%,30svh);border-radius:16px}.info{margin-top:20px}h1{font-size:23px}.artist{font-size:15px;margin-top:4px}.actions{margin-top:20px;gap:8px}.btn-primary{min-height:48px}}
@media(min-width:760px),(orientation:landscape) and (min-width:560px){main{max-width:920px;padding:32px 40px}.track{display:grid;grid-template-columns:minmax(0,5fr) minmax(0,6fr);gap:clamp(28px,6vw,64px);align-items:center}.cover{width:min(100%,64vh);width:min(100%,64svh);justify-self:start}.info{margin-top:0}h1{font-size:clamp(26px,3.4vw,38px)}}`;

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
  code,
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
  const openHref = buildOpenAppHref({ code, canonicalSelfUrl, isAndroid });

  // The duration shares the first line under the title: a QR link carries no album, so it never hangs alone.
  const lines = [artist && `<p class="artist">${escapeHtml(artist)}</p>`, distinctAlbum && `<p class="album">${escapeHtml(distinctAlbum)}</p>`].filter(Boolean);
  const time = durationLabel ? `<span class="time">${escapeHtml(durationLabel)}</span>` : "";
  const byline = lines.length || time ? `<div class="byline">${lines[0] || ""}${time}</div>${lines[1] || ""}` : "";

  const wechatBanner = isWeChat
    ? `<div class="notice" role="status">${escapeHtml(t.wechatBanner)}</div>`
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
${coverUrl ? `<div class="backdrop" aria-hidden="true"><img src="${escapeHtml(coverUrl)}" alt="" referrerpolicy="no-referrer"></div>` : ""}
<main>
<div class="brand">${BRAND_WORDMARK_SVG}</div>
${wechatBanner}
<div id="not-installed-banner" class="notice" role="status" hidden>${escapeHtml(t.notInstalledBanner)}</div>
<section class="track">
<img class="cover" src="${escapeHtml(ogImage)}" alt="${escapeHtml(title)}" width="392" height="392" referrerpolicy="no-referrer">
<div class="info">
<h1>${escapeHtml(title)}</h1>
${byline}
<div class="actions">
<a class="btn btn-primary" href="${escapeHtml(openHref)}">${escapeHtml(t.openAppCta)}</a>
<div class="sub-actions">
<button type="button" id="copy-btn" class="btn link" data-url="${escapeHtml(canonicalSelfUrl)}" data-copied="${escapeHtml(t.copiedLink)}">${escapeHtml(t.copyLink)}</button>
<a class="btn link" href="${escapeHtml(downloadUrl)}" rel="noopener noreferrer">${escapeHtml(t.downloadShort)}</a>
</div>
</div>
</div>
</section>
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
<section class="track">
<img class="cover" src="${escapeHtml(ogImage)}" alt="" width="392" height="392" referrerpolicy="no-referrer">
<div class="info">
<h1>Asuka Mujica</h1>
<p class="artist">${escapeHtml(message)}</p>
<div class="actions">
<a class="btn btn-primary" href="${escapeHtml(downloadUrl)}" rel="noopener noreferrer">${escapeHtml(t.downloadApp)}</a>
</div>
</div>
</section>
</main>
</body>
</html>`;
}
