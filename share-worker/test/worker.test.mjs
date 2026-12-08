import assert from "node:assert/strict";
import test from "node:test";
import { computeCoverCacheUrl, pickBestItunesCover, resolveItunesCover, validateAndUpgradeArtworkUrl } from "../src/cover.mjs";
import { parseAcceptLanguage } from "../src/i18n.mjs";
import { createWorkerHandler } from "../src/index.mjs";
import { normalizeBasePath } from "../src/sanitize.mjs";

function createMemoryCache() {
  const store = new Map();
  return {
    store,
    async match(request) {
      const key = typeof request === "string" ? request : request.url;
      const entry = store.get(key);
      return entry ? entry.clone() : undefined;
    },
    async put(request, response) {
      const key = typeof request === "string" ? request : request.url;
      store.set(key, response.clone());
    },
  };
}

test("GET /.well-known/assetlinks.json returns dev.asukamujica.app App Links with SHA-256 fingerprint", async () => {
  const worker = createWorkerHandler({ cache: createMemoryCache() });
  const res = await worker.fetch(
    new Request("https://share.asuka-mujica.rei.ci/.well-known/assetlinks.json"),
  );
  assert.equal(res.status, 200);
  assert.match(res.headers.get("content-type") || "", /^application\/json/i);
  assert.equal(res.headers.get("cache-control"), "public, max-age=86400");
  const json = await res.json();
  assert.equal(Array.isArray(json), true);
  assert.equal(json.length, 1);
  assert.deepEqual(json[0].relation, ["delegate_permission/common.handle_all_urls"]);
  assert.equal(json[0].target.namespace, "android_app");
  assert.equal(json[0].target.package_name, "dev.asukamujica.app");
  assert.deepEqual(json[0].target.sha256_cert_fingerprints, [
    "80:B7:3A:99:31:E3:5D:84:EB:86:B1:68:BD:C2:61:94:4C:FF:DC:CF:5E:9F:B0:DF:E7:71:5D:A4:7D:B4:D0:A0",
  ]);
});

test("GET /og-default.png returns a valid PNG binary with immutable caching", async () => {
  const worker = createWorkerHandler({ cache: createMemoryCache() });
  const res = await worker.fetch(
    new Request("https://share.asuka-mujica.rei.ci/og-default.png"),
  );
  assert.equal(res.status, 200);
  assert.equal(res.headers.get("content-type"), "image/png");
  assert.equal(res.headers.get("cache-control"), "public, max-age=31536000, immutable");
  const bytes = new Uint8Array(await res.arrayBuffer());
  assert.ok(bytes.length > 1024, "PNG should be non-trivial image data");
  // Verify 8-byte PNG magic signature: 89 50 4E 47 0D 0A 1A 0A.
  assert.deepEqual(Array.from(bytes.slice(0, 8)), [0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]);
  // Verify IHDR chunk dimensions are 512x512.
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  assert.equal(view.getUint32(16, false), 512);
  assert.equal(view.getUint32(20, false), 512);
});

test("favicon endpoints return theme-aware PNGs and valid ICO with immutable caching", async () => {
  const worker = createWorkerHandler({ cache: createMemoryCache() });
  const icoRes = await worker.fetch(new Request("https://share.asuka-mujica.rei.ci/favicon.ico"));
  assert.equal(icoRes.status, 200);
  assert.equal(icoRes.headers.get("content-type"), "image/x-icon");
  assert.equal(icoRes.headers.get("cache-control"), "public, max-age=31536000, immutable");
  const icoBytes = new Uint8Array(await icoRes.arrayBuffer());
  assert.deepEqual(Array.from(icoBytes.slice(0, 4)), [0x00, 0x00, 0x01, 0x00]);

  for (const path of ["/favicon-light.png", "/favicon-dark.png"]) {
    const res = await worker.fetch(new Request(`https://share.asuka-mujica.rei.ci${path}`));
    assert.equal(res.status, 200);
    assert.equal(res.headers.get("content-type"), "image/png");
    const b = new Uint8Array(await res.arrayBuffer());
    assert.deepEqual(Array.from(b.slice(0, 8)), [0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]);
  }
});

test("GET /s escapes XSS payloads, strips embedded URLs, enforces security headers, and never auto-redirects", async () => {
  const cache = createMemoryCache();
  const worker = createWorkerHandler({ cache });
  const url =
    "https://share.asuka-mujica.rei.ci/s?" +
    new URLSearchParams({
      title: `<script>alert("xss")</script> https://evil.test/phish 春日影\nNext`,
      artist: `MyGO"><img src=x onerror=alert(1)> http://bad.example/a`,
      album: `Album'<b>bold</b>`,
      duration: "309",
      cover: "https://evil.test/nsfw.jpg",
      redirect: "https://evil.test/hijack",
    }).toString();

  const res = await worker.fetch(
    new Request(url, { headers: { "User-Agent": "Mozilla/5.0 (Macintosh; Intel Mac OS X)" } }),
  );
  assert.equal(res.status, 200);
  assert.equal(res.headers.get("x-robots-tag"), "noindex, nofollow");
  assert.equal(res.headers.get("x-content-type-options"), "nosniff");
  assert.equal(res.headers.get("referrer-policy"), "no-referrer");
  assert.equal(res.headers.get("cache-control"), "public, max-age=604800, s-maxage=604800");
  const csp = res.headers.get("content-security-policy") || "";
  assert.ok(csp.includes("img-src 'self' https://*.dzcdn.net https://*.mzstatic.com https://i.scdn.co"));
  assert.ok(csp.includes("default-src 'none'"));
  assert.ok(!csp.includes("script-src 'unsafe-inline'"));

  const html = await res.text();
  // Raw XSS tags and embedded URLs are completely neutralized.
  assert.ok(!html.includes("<script>alert("));
  assert.ok(!html.includes("<img src=x"));
  assert.ok(!html.includes("<b>bold</b>"));
  assert.ok(!html.includes("evil.test"));
  assert.ok(!html.includes("bad.example"));
  assert.ok(html.includes("&lt;script&gt;alert(&quot;xss&quot;)&lt;/script&gt; 春日影 Next"));
  assert.ok(html.includes("Album&#39;&lt;b&gt;bold&lt;/b&gt;"));
  // Ignores attacker-supplied cover and redirect query params.
  assert.ok(html.includes("https://share.asuka-mujica.rei.ci/og-default.png"));
  assert.ok(html.includes("https://github.com/ReiSuzunami/AsukaMujica/releases/latest"));
  // Zero audio playback and zero automatic redirect on page load.
  assert.ok(!html.includes("<audio"));
  assert.ok(!html.includes('http-equiv="refresh"'));
  assert.ok(!/location\s*\.\s*(href|replace|assign)\s*=/.test(html));
  // Non-Android uses asuka-mujica://share?... scheme and no WeChat banner.
  assert.ok(html.includes('href="asuka-mujica://share?title='));
  assert.ok(!html.includes("点击右上角在浏览器中打开"));
  // OG description avoids repeating artist and invites listener warmly.
  assert.ok(html.includes("打开 Asuka Mujica 一起听"));
});

test("OG preview uses Plan B natural i18n copy (zh-CN & en), no dots/parentheses, and compact duration", async () => {
  const worker = createWorkerHandler({ cache: createMemoryCache() });

  // zh-CN (bot without Accept-Language on CJK metadata)
  const rZh = await worker.fetch(
    new Request("https://share.asuka-mujica.rei.ci/s?title=%E6%98%A5%E6%97%A5%E5%BD%B1&artist=MyGO%21%21%21%21%21&album=%E8%BF%B7%E8%B7%A1%E6%B3%A2&duration=256"),
  );
  assert.equal(rZh.headers.get("vary"), "User-Agent, Accept-Language");
  const hZh = await rZh.text();
  assert.ok(hZh.includes('<html lang="zh-CN">'));
  assert.ok(hZh.includes('<meta property="og:title" content="一起听《春日影》">'));
  assert.ok(hZh.includes('<meta property="og:description" content="MyGO!!!!! 演唱，收录于《迷跡波》，时长 4m16s">'));
  assert.ok(hZh.includes("打开 Asuka Mujica 一起听"));
  assert.ok(!hZh.includes("·"));

  // zh-CN via Accept-Language on Latin single (deduplicates album == title, formats 1m20s, no parentheses)
  const rZhSingle = await worker.fetch(
    new Request("https://share.asuka-mujica.rei.ci/s?title=Lemon&artist=Kenshi%20Yonezu&album=Lemon&duration=80", {
      headers: { "Accept-Language": "zh-CN,zh;q=0.9,en;q=0.8" },
    }),
  );
  const hZhSingle = await rZhSingle.text();
  assert.ok(hZhSingle.includes('<meta property="og:title" content="一起听《Lemon》">'));
  assert.ok(hZhSingle.includes('<meta property="og:description" content="Kenshi Yonezu 演唱，时长 1m20s">'));

  // en via Accept-Language (and bot heuristic on Latin metadata)
  const rEn = await worker.fetch(
    new Request("https://share.asuka-mujica.rei.ci/s?title=Blinding%20Lights&artist=The%20Weeknd&album=After%20Hours&duration=200", {
      headers: { "Accept-Language": "en-US,en;q=0.9,zh-CN;q=0.5" },
    }),
  );
  const hEn = await rEn.text();
  assert.ok(hEn.includes('<html lang="en">'));
  assert.ok(hEn.includes('<meta property="og:title" content="Listen to “Blinding Lights” Together">'));
  assert.ok(hEn.includes('<meta property="og:description" content="By The Weeknd, from After Hours, 3m20s">'));
  assert.ok(hEn.includes("Open Asuka Mujica to Listen"));
  assert.ok(hEn.includes("Copy Link"));
  assert.ok(hEn.includes("Download App"));
  assert.ok(hEn.includes('class="brand-svg"'));
  assert.ok(hEn.includes('<meta name="theme-color" content="#f6f5f9" media="(prefers-color-scheme: light)">'));
  assert.ok(hEn.includes('<meta name="theme-color" content="#121118" media="(prefers-color-scheme: dark)">'));
  assert.ok(hEn.includes("height:26px"));
  assert.ok(hEn.includes("white-space:nowrap"));
  assert.ok(!hEn.includes("·"));

  // Explicit ?lang=en overrides CJK heuristic cleanly
  const rEnOverride = await worker.fetch(
    new Request("https://share.asuka-mujica.rei.ci/s?title=%E6%98%A5%E6%97%A5%E5%BD%B1&artist=MyGO%21%21%21%21%21&duration=80&lang=en"),
  );
  const hEnOverride = await rEnOverride.text();
  assert.ok(hEnOverride.includes('<meta property="og:title" content="Listen to “春日影” Together">'));
  assert.ok(hEnOverride.includes('<meta property="og:description" content="By MyGO!!!!!, 1m20s">'));
});

test("GET /s adapts primary link for Android intent, desktop scheme, and MicroMessenger WeChat hint", async () => {
  const cache = createMemoryCache();
  const worker = createWorkerHandler({ cache });
  const target =
    "https://share.asuka-mujica.rei.ci/s?title=%E6%98%A5%E6%97%A5%E5%BD%B1&artist=MyGO%21%21%21%21%21&duration=309";

  // Android Chrome -> intent:// URI with #not-installed fallback hash, hidden notice element, and no WeChat banner.
  const androidRes = await worker.fetch(
    new Request(target, {
      headers: {
        "User-Agent": "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 Chrome/124.0.0.0 Mobile",
      },
    }),
  );
  const androidHtml = await androidRes.text();
  assert.ok(
    androidHtml.includes(
      "intent://share?title=%E6%98%A5%E6%97%A5%E5%BD%B1&amp;artist=MyGO%21%21%21%21%21&amp;duration=309#Intent;scheme=asuka-mujica;package=dev.asukamujica.app;S.browser_fallback_url=https%3A%2F%2Fshare.asuka-mujica.rei.ci%2Fs%3Ftitle%3D%25E6%2598%25A5%25E6%2597%25A5%25E5%25BD%25B1%26artist%3DMyGO%2521%2521%2521%2521%2521%26duration%3D309%23not-installed;end",
    ),
  );
  assert.ok(androidHtml.includes('id="not-installed-banner"'));
  assert.ok(!androidHtml.includes("点击右上角在浏览器中打开"));

  // Desktop -> asuka-mujica://share?... scheme.
  const desktopRes = await worker.fetch(
    new Request(target, { headers: { "User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64)" } }),
  );
  const desktopHtml = await desktopRes.text();
  assert.ok(
    desktopHtml.includes(
      'href="asuka-mujica://share?title=%E6%98%A5%E6%97%A5%E5%BD%B1&amp;artist=MyGO%21%21%21%21%21&amp;duration=309"',
    ),
  );
  assert.ok(!desktopHtml.includes("intent://share"));

  // WeChat (MicroMessenger) -> shows open-in-browser prompt banner.
  const wechatRes = await worker.fetch(
    new Request(target, {
      headers: {
        "User-Agent": "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 MicroMessenger/8.0.48",
      },
    }),
  );
  const wechatHtml = await wechatRes.text();
  assert.ok(wechatHtml.includes("点击右上角在浏览器中打开"));
});

test("GET /s rejects open-redirect attempts via query params or tampered GITHUB_RELEASES_URL", async () => {
  const worker = createWorkerHandler({ cache: createMemoryCache() });
  const res = await worker.fetch(
    new Request(
      "https://share.asuka-mujica.rei.ci/s?title=Lemon&url=https://evil.test&next=https://evil.test&fallback=https://evil.test",
    ),
    { GITHUB_RELEASES_URL: "https://evil.test/malware.apk" },
  );
  assert.equal(res.status, 200);
  const html = await res.text();
  assert.ok(!html.includes("evil.test"));
  assert.ok(html.includes("https://github.com/ReiSuzunami/AsukaMujica/releases/latest"));
});

test("cover cache keys use same-zone origin, isolate albums, and disambiguate albumless durations", async () => {
  const k1 = await computeCoverCacheUrl("春日影", "MyGO!!!!!", "迷跡波", "https://share.asuka-mujica.rei.ci", 309);
  const k2 = await computeCoverCacheUrl("春日影", "MyGO!!!!!", "春日影 Single", "https://share.asuka-mujica.rei.ci", 309);
  const k3 = await computeCoverCacheUrl("春日影", "MyGO!!!!!", "", "https://share.asuka-mujica.rei.ci", 120);
  const k4 = await computeCoverCacheUrl("春日影", "MyGO!!!!!", "", "https://share.asuka-mujica.rei.ci", 240);
  assert.match(k1, /^https:\/\/share\.asuka-mujica\.rei\.ci\/__cache\/cover\/v2\/[0-9a-f]{64}$/);
  assert.notEqual(k1, k2);
  assert.notEqual(k1, k3);
  assert.notEqual(k2, k3);
  assert.notEqual(k3, k4);

  // External callers must never access synthetic /__cache/* routes.
  const worker = createWorkerHandler({ cache: createMemoryCache() });
  const internalProbe = await worker.fetch(new Request(k1));
  assert.equal(internalProbe.status, 404);
});

test("iTunes cover lookup matches exact album + duration, upgrades mzstatic URL, caches hits/misses, and degrades safely on 429", async () => {
  // Artwork validator strictly allows https://*.mzstatic.com and upgrades 100x100bb / 60x60bb -> 600x600bb.
  assert.equal(
    validateAndUpgradeArtworkUrl("https://is1-ssl.mzstatic.com/image/thumb/Music/v4/a/100x100bb.jpg"),
    "https://is1-ssl.mzstatic.com/image/thumb/Music/v4/a/600x600bb.jpg",
  );
  assert.equal(
    validateAndUpgradeArtworkUrl("https://is1-ssl.mzstatic.com/image/thumb/Music/v4/a/60x60bb.jpg"),
    "https://is1-ssl.mzstatic.com/image/thumb/Music/v4/a/600x600bb.jpg",
  );
  assert.equal(validateAndUpgradeArtworkUrl("http://is1-ssl.mzstatic.com/100x100bb.jpg"), null);
  assert.equal(validateAndUpgradeArtworkUrl("https://evil.mzstatic.com.attacker.test/100x100bb.jpg"), null);

  const cache = createMemoryCache();
  let apiCalls = 0;
  const mockFetch = async (u) => {
    apiCalls += 1;
    if (u.includes("deezer")) {
      return new Response(JSON.stringify({ data: [] }), { status: 200, headers: { "Content-Type": "application/json" } });
    }
    return new Response(
      JSON.stringify({
        results: [
          {
            trackName: "Haruhikage",
            artistName: "MyGO!!!!!",
            collectionName: "Best Hits Compilation",
            trackTimeMillis: 330000,
            artworkUrl100: "https://is1-ssl.mzstatic.com/image/thumb/wrong/100x100bb.jpg",
          },
          {
            trackName: "Haruhikage",
            artistName: "MyGO!!!!!",
            collectionName: "Meisekiha",
            trackTimeMillis: 308500,
            artworkUrl100: "https://is1-ssl.mzstatic.com/image/thumb/exact/100x100bb.jpg",
          },
          {
            trackName: "Haruhikage",
            artistName: "MyGO!!!!!",
            collectionName: "Meisekiha",
            trackTimeMillis: 309000,
            artworkUrl100: "https://evil.example/fake/100x100bb.jpg",
          },
        ],
      }),
      { status: 200, headers: { "Content-Type": "application/json" } },
    );
  };

  const worker = createWorkerHandler({ cache, fetchFn: mockFetch });
  const env = { ENABLE_ITUNES_COVER: "true" };
  const reqUrl =
    "https://share.asuka-mujica.rei.ci/s?title=Haruhikage&artist=MyGO%21%21%21%21%21&album=Meisekiha&duration=309";

  const first = await worker.fetch(new Request(reqUrl, { headers: { "User-Agent": "Desktop" } }), env);
  assert.equal(first.status, 200);
  const firstHtml = await first.text();
  assert.ok(firstHtml.includes("https://is1-ssl.mzstatic.com/image/thumb/exact/600x600bb.jpg"));
  assert.ok(!firstHtml.includes("wrong/600x600bb"));
  assert.ok(!firstHtml.includes("evil.example"));
  assert.equal(apiCalls, 2);

  // Different UA misses Layer-1 HTML cache but hits Layer-2 cover cache (no extra upstream calls).
  const second = await worker.fetch(
    new Request(reqUrl, { headers: { "User-Agent": "Mozilla/5.0 (Linux; Android 14)" } }),
    env,
  );
  assert.equal(second.status, 200);
  const secondHtml = await second.text();
  assert.ok(secondHtml.includes("https://is1-ssl.mzstatic.com/image/thumb/exact/600x600bb.jpg"));
  assert.equal(apiCalls, 2);

  // Layer-2 cover hit has 7-day TTL.
  const coverKey = await computeCoverCacheUrl("Haruhikage", "MyGO!!!!!", "Meisekiha");
  assert.equal(cache.store.get(coverKey)?.headers.get("cache-control"), "public, max-age=604800");

  // Negative cache on empty results uses 6-hour TTL and prevents repeat upstream calls.
  let missCalls = 0;
  const missRes = await resolveItunesCover(
    { title: "Unknown Track", artist: "Nobody", album: "", durationSec: 0 },
    {
      cache,
      fetchFn: async (u) => {
        missCalls += 1;
        return new Response(
          JSON.stringify(u.includes("deezer") ? { data: [] } : { results: [] }),
          { status: 200 },
        );
      },
    },
  );
  assert.equal(missRes.coverUrl, null);
  assert.equal(missRes.transientError, false);
  assert.equal(missCalls, 2);
  assert.equal(cache.store.get(missRes.cacheUrl)?.headers.get("cache-control"), "public, max-age=21600");
  const missAgain = await resolveItunesCover(
    { title: "Unknown Track", artist: "Nobody", album: "", durationSec: 0 },
    { cache, fetchFn: async () => { missCalls += 1; return new Response("{}", { status: 200 }); } },
  );
  assert.equal(missAgain.fromCache, true);
  assert.equal(missCalls, 2);

  // Both upstreams returning 429 degrade immediately to /og-default.png without caching in Layer 1 or Layer 2.
  const rateLimitCache = createMemoryCache();
  let rlCalls = 0;
  const rlWorker = createWorkerHandler({
    cache: rateLimitCache,
    fetchFn: async () => {
      rlCalls += 1;
      return new Response("Too Many Requests", { status: 429 });
    },
  });
  const rlRes = await rlWorker.fetch(
    new Request("https://share.asuka-mujica.rei.ci/s?title=RateLimited&artist=Band"),
    env,
  );
  assert.equal(rlRes.status, 200);
  assert.equal(rlRes.headers.get("cache-control"), "no-store");
  const rlHtml = await rlRes.text();
  assert.ok(rlHtml.includes("https://share.asuka-mujica.rei.ci/og-default.png"));
  assert.equal(rlCalls, 2);
  assert.equal(rateLimitCache.store.size, 0);

  // Deezer primary wins over iTunes when both run in parallel and caches for 7d.
  const fbCache = createMemoryCache();
  let fbCalls = 0;
  const fbWorker = createWorkerHandler({
    cache: fbCache,
    fetchFn: async (u) => {
      fbCalls += 1;
      if (u.includes("api.deezer.com")) {
        return new Response(
          JSON.stringify({
            data: [
              {
                title: "SilhouetteDance",
                duration: 209,
                artist: { name: "MyGO!!!!!" },
                album: {
                  title: "MEISEKIHA",
                  cover_big: "https://cdn-images.dzcdn.net/images/cover/abc123/500x500-000000-80-0-0.jpg",
                },
              },
            ],
          }),
          { status: 200, headers: { "Content-Type": "application/json" } },
        );
      }
      return new Response(JSON.stringify({ results: [] }), {
        status: 200,
        headers: { "Content-Type": "application/json" },
      });
    },
  });
  const fbRes = await fbWorker.fetch(
    new Request("https://share.asuka-mujica.rei.ci/s?title=%E5%BD%B1%E8%89%B2%E8%88%9E&artist=MyGO%21%21%21%21%21&album=%E8%BF%B7%E8%B7%A1%E6%B3%A2&duration=209"),
    env,
  );
  assert.equal(fbRes.status, 200);
  assert.equal(fbRes.headers.get("cache-control"), "public, max-age=604800, s-maxage=604800");
  assert.equal(fbRes.headers.get("x-share-cover"), "deezer-hit");
  assert.equal(fbCalls, 2);
  assert.ok((await fbRes.text()).includes("https://cdn-images.dzcdn.net/images/cover/abc123/500x500-000000-80-0-0.jpg"));
});

test("partial transient errors, Deezer JSON quota errors, confirmed-miss 6h TTL, body timeout, cross-script guard, subpath & q-weight", async () => {
  const env = { ENABLE_ITUNES_COVER: "true" };

  // 1. Deezer HTTP 200 {"error":{code:4}} quota error + iTunes empty => no-store, zero cache writes.
  const quotaCache = createMemoryCache();
  const quotaWorker = createWorkerHandler({
    cache: quotaCache,
    fetchFn: async (u) => {
      if (u.includes("deezer")) {
        return new Response(JSON.stringify({ error: { type: "Exception", message: "Quota limit exceeded", code: 4 } }), {
          status: 200,
          headers: { "Content-Type": "application/json" },
        });
      }
      return new Response(JSON.stringify({ results: [] }), { status: 200 });
    },
  });
  const quotaRes = await quotaWorker.fetch(
    new Request("https://share.asuka-mujica.rei.ci/s?title=QuotaSong&artist=Band"),
    env,
  );
  assert.equal(quotaRes.status, 200);
  assert.equal(quotaRes.headers.get("cache-control"), "no-store");
  assert.equal(quotaCache.store.size, 0);

  // 2. Partial failure: Deezer 200 empty + iTunes 429 => no-store, zero cache writes.
  const partialCache = createMemoryCache();
  const partialWorker = createWorkerHandler({
    cache: partialCache,
    fetchFn: async (u) => {
      if (u.includes("deezer")) return new Response(JSON.stringify({ data: [] }), { status: 200 });
      return new Response("Too Many Requests", { status: 429 });
    },
  });
  const partialRes = await partialWorker.fetch(
    new Request("https://share.asuka-mujica.rei.ci/s?title=PartialFail&artist=Band"),
    env,
  );
  assert.equal(partialRes.headers.get("cache-control"), "no-store");
  assert.equal(partialCache.store.size, 0);

  // 3. Confirmed miss (both catalogs 200 empty) caps Layer-1 HTML cache at 6h (21600s), matching Layer-2.
  const missCache = createMemoryCache();
  const missWorker = createWorkerHandler({
    cache: missCache,
    fetchFn: async (u) => new Response(JSON.stringify(u.includes("deezer") ? { data: [] } : { results: [] }), { status: 200 }),
  });
  const missPage = await missWorker.fetch(
    new Request("https://share.asuka-mujica.rei.ci/s?title=ConfirmedMiss&artist=Nobody"),
    env,
  );
  assert.equal(missPage.headers.get("cache-control"), "public, max-age=21600, s-maxage=21600");
  assert.equal(missPage.headers.get("x-share-cover"), "miss");

  // 4. Shared deadline aborts slow response body reads (res.json() hang) promptly.
  const start = Date.now();
  const slowBodyRes = await resolveItunesCover(
    { title: "SlowBody", artist: "Band", album: "", durationSec: 180 },
    {
      cache: createMemoryCache(),
      timeoutMs: 35,
      fetchFn: async () => ({
        ok: true,
        status: 200,
        json: () => new Promise(() => {}),
      }),
    },
  );
  assert.equal(slowBodyRes.transientError, true);
  assert.ok(Date.now() - start < 250, "Slow body read should abort near the shared deadline");

  // 5. Cross-script fallback rejects same-script wrong artist/title even on single result, keeps true cross-script.
  const wrongSameScript = pickBestItunesCover(
    [
      {
        trackName: "Hello",
        artistName: "Wrong Singer",
        collectionName: "Wrong Album",
        trackTimeMillis: 200000,
        artworkUrl100: "https://is1-ssl.mzstatic.com/image/thumb/x/100x100bb.jpg",
      },
    ],
    { title: "Hello", artist: "Right Singer", album: "Right Album", durationSec: 200 },
  );
  assert.equal(wrongSameScript, null);
  const wrongSameScriptTitle = pickBestItunesCover(
    [
      {
        trackName: "Completely Other Song",
        artistName: "MyGO!!!!!",
        collectionName: "MEISEKIHA",
        trackTimeMillis: 209000,
        artworkUrl100: "https://is1-ssl.mzstatic.com/image/thumb/x/100x100bb.jpg",
      },
    ],
    { title: "SilhouetteDance", artist: "MyGO!!!!!", album: "MEISEKIHA", durationSec: 209 },
  );
  assert.equal(wrongSameScriptTitle, null);
  const validCrossScriptArtist = pickBestItunesCover(
    [
      {
        trackName: "晴天",
        artistName: "Jay Chou",
        collectionName: "叶惠美",
        trackTimeMillis: 269000,
        artworkUrl100: "https://is1-ssl.mzstatic.com/image/thumb/jay/100x100bb.jpg",
      },
    ],
    { title: "晴天", artist: "周杰伦", album: "叶惠美", durationSec: 269 },
  );
  assert.equal(validCrossScriptArtist, "https://is1-ssl.mzstatic.com/image/thumb/jay/600x600bb.jpg");

  // 6. Subpath validation aligns with mobile client: allows valid ".." in segment name, rejects dot segments.
  assert.equal(normalizeBasePath("/label..archive/"), "/label..archive");
  assert.equal(normalizeBasePath("/music/%2e%2e"), "");
  assert.equal(normalizeBasePath("/music/%2e"), "");
  assert.equal(normalizeBasePath("/music/.."), "");
  assert.equal(normalizeBasePath("/music/%ZZ"), "");

  // 7. Malformed Accept-Language q-weights are skipped instead of prefix-parsed.
  assert.equal(parseAcceptLanguage("zh-CN;q=0.9.9, en;q=0.8"), "en");
  assert.equal(parseAcceptLanguage("en;q=1.5, zh-CN;q=0.5"), "zh-CN");
  assert.equal(parseAcceptLanguage("zh-CN;q=0.9, en;q=0.8"), "zh-CN");
});

test("Layer-1 HTML cache normalizes query params, handles missing title with 400, and degrades on iTunes timeout", async () => {
  const cache = createMemoryCache();
  let coverCalls = 0;
  const worker = createWorkerHandler({
    cache,
    timeoutMs: 25,
    fetchFn: async (_url, init) => {
      coverCalls += 1;
      return new Promise((_resolve, reject) => {
        init.signal?.addEventListener("abort", () => reject(new Error("aborted")));
      });
    },
  });

  // Missing title returns 400 no-store fallback page without polluting cache.
  const emptyRes = await worker.fetch(new Request("https://share.asuka-mujica.rei.ci/s?artist=Only"));
  assert.equal(emptyRes.status, 400);
  assert.equal(emptyRes.headers.get("cache-control"), "no-store");
  assert.equal(cache.store.size, 0);

  // Equivalent normalized queries share one Layer-1 HTML cache entry (ignoring unknown tracking params).
  const r1 = await worker.fetch(
    new Request("https://share.asuka-mujica.rei.ci/s?title=Lemon&artist=Yonezu&utm_source=chat"),
  );
  assert.equal(r1.status, 200);
  const sizeAfterFirst = cache.store.size;
  const r2 = await worker.fetch(
    new Request("https://share.asuka-mujica.rei.ci/s?artist=Yonezu&title=Lemon"),
  );
  assert.equal(r2.status, 200);
  assert.equal(cache.store.size, sizeAfterFirst);

  // Upstream timeout falls back immediately to /og-default.png without caching.
  const timeoutRes = await worker.fetch(
    new Request("https://share.asuka-mujica.rei.ci/s?title=SlowSong&artist=SlowBand"),
    { ENABLE_ITUNES_COVER: "true" },
  );
  assert.equal(timeoutRes.status, 200);
  assert.equal(timeoutRes.headers.get("cache-control"), "no-store");
  assert.ok((await timeoutRes.text()).includes("https://share.asuka-mujica.rei.ci/og-default.png"));
  assert.equal(coverCalls, 2);
  assert.equal(cache.store.size, sizeAfterFirst);
});

test("BASE_PATH supports subpath deployments for third-party self-hosting", async () => {
  const worker = createWorkerHandler({ cache: createMemoryCache() });
  const env = { BASE_PATH: "/music/" };

  const res = await worker.fetch(
    new Request("https://example.com/music/s?title=Lemon&artist=Kenshi%20Yonezu", {
      headers: { "User-Agent": "Mozilla/5.0 (Linux; Android 14)" },
    }),
    env,
  );
  assert.equal(res.status, 200);
  const html = await res.text();
  assert.ok(html.includes('content="https://example.com/music/og-default.png"'));
  assert.ok(html.includes('content="https://example.com/music/s?title=Lemon&amp;artist=Kenshi%20Yonezu"'));
  assert.ok(html.includes("S.browser_fallback_url=https%3A%2F%2Fexample.com%2Fmusic%2Fs%3Ftitle%3DLemon%26artist%3DKenshi%2520Yonezu%23not-installed;end"));

  const png = await worker.fetch(new Request("https://example.com/music/og-default.png"), env);
  assert.equal(png.status, 200);
  assert.equal(png.headers.get("content-type"), "image/png");

  const rootRes = await worker.fetch(new Request("https://example.com/s?title=Lemon"), env);
  assert.equal(rootRes.status, 404);

  const wellKnown = await worker.fetch(new Request("https://example.com/.well-known/assetlinks.json"), env);
  assert.equal(wellKnown.status, 200);
});

test("delta review regressions: parallel Spotify hang, malformed 200 JSON shape, whitespace title->q, non-ASCII BASE_PATH, q=0/duplicate q, and downloadUrl cache isolation", async () => {
  // 1. Hanging Spotify never blocks healthy Deezer in parallel.
  const spCache = createMemoryCache();
  let sawDeezer = false;
  const spRes = await resolveItunesCover(
    { title: "Haruhikage", artist: "MyGO!!!!!", album: "Meisekiha", durationSec: 256 },
    {
      cache: spCache,
      timeoutMs: 40,
      spotifyClientId: "cid",
      spotifyClientSecret: "csec",
      fetchFn: async (u) => {
        if (u.includes("spotify.com")) return { ok: true, status: 200, json: () => new Promise(() => {}) };
        if (u.includes("api.deezer.com")) {
          sawDeezer = true;
          return new Response(
            JSON.stringify({
              data: [
                {
                  title: "Haruhikage",
                  duration: 256,
                  artist: { name: "MyGO!!!!!" },
                  album: { title: "Meisekiha", cover_big: "https://cdn-images.dzcdn.net/images/cover/sp1/500x500.jpg" },
                },
              ],
            }),
            { status: 200, headers: { "Content-Type": "application/json" } },
          );
        }
        return new Response(JSON.stringify({ results: [] }), { status: 200 });
      },
    },
  );
  assert.equal(sawDeezer, true);
  assert.equal(spRes.status, "deezer-hit");
  assert.equal(spRes.coverUrl, "https://cdn-images.dzcdn.net/images/cover/sp1/500x500.jpg");

  // 2. Unexpected HTTP 200 JSON shapes (array from Deezer, missing results from iTunes) are transient errors, never 6h negative cache.
  const shapeCache = createMemoryCache();
  const shapeWorker = createWorkerHandler({
    cache: shapeCache,
    fetchFn: async (u) =>
      new Response(JSON.stringify(u.includes("deezer") ? [] : { unexpected: true }), { status: 200 }),
  });
  const shapeRes = await shapeWorker.fetch(
    new Request("https://share.asuka-mujica.rei.ci/s?title=ShapeTest&artist=Band"),
    { ENABLE_ITUNES_COVER: "true" },
  );
  assert.equal(shapeRes.status, 200);
  assert.equal(shapeRes.headers.get("cache-control"), "no-store");
  assert.equal(shapeCache.store.size, 0);

  // 3. Whitespace-only title falls back to valid q parameter.
  const basicWorker = createWorkerHandler({ cache: createMemoryCache() });
  const wsRes = await basicWorker.fetch(new Request("https://share.asuka-mujica.rei.ci/s?title=%20%20&q=Lemon"));
  assert.equal(wsRes.status, 200);
  assert.ok((await wsRes.text()).includes("Lemon"));

  // 4. Non-ASCII BASE_PATH matches percent-encoded request pathname instead of 404.
  const cjkPathRes = await basicWorker.fetch(
    new Request("https://example.com/%E9%9F%B3%E4%B9%90/s?title=Lemon"),
    { BASE_PATH: "/音乐" },
  );
  assert.equal(cjkPathRes.status, 200);

  // 5. Duplicate q= is rejected and q=0 excludes that locale even against CJK heuristic.
  const dupQRes = await basicWorker.fetch(
    new Request("https://share.asuka-mujica.rei.ci/s?title=Lemon", {
      headers: { "Accept-Language": "zh-CN;q=0.5;q=0.9, en;q=0.4" },
    }),
  );
  assert.ok((await dupQRes.text()).includes('lang="en"'));
  const zeroQRes = await basicWorker.fetch(
    new Request("https://share.asuka-mujica.rei.ci/s?title=%E6%98%A5%E6%97%A5%E5%BD%B1", {
      headers: { "Accept-Language": "zh-CN;q=0" },
    }),
  );
  assert.ok((await zeroQRes.text()).includes('lang="en"'));

  // 6. Changing GITHUB_RELEASES_URL isolates Layer-1 HTML cache.
  const dlCache = createMemoryCache();
  const dlWorker = createWorkerHandler({ cache: dlCache });
  const rOld = await dlWorker.fetch(
    new Request("https://share.asuka-mujica.rei.ci/s?title=CacheTest"),
    { GITHUB_RELEASES_URL: "https://github.com/ReiSuzunami/AsukaMujica/releases/tag/v0.1.2" },
  );
  const rNew = await dlWorker.fetch(
    new Request("https://share.asuka-mujica.rei.ci/s?title=CacheTest"),
    { GITHUB_RELEASES_URL: "https://github.com/ReiSuzunami/AsukaMujica/releases/tag/v0.1.3" },
  );
  assert.ok((await rOld.text()).includes("/releases/tag/v0.1.2"));
  assert.ok((await rNew.text()).includes("/releases/tag/v0.1.3"));
});
