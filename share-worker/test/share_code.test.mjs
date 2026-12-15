import assert from "node:assert/strict";
import test from "node:test";
import { createWorkerHandler } from "../src/index.mjs";
import { buildShareCode, parseShareCode } from "../src/share_code.mjs";

// The same vectors as src/models/share_link_test.asuka (payload bytes cover every length mod 5).
const VECTORS = [
  ["42mklzuxuxs33mi7jv4uotzbeeqscii7gmydsh7ix636rn5b42z2e", { title: "春日影", artist: "MyGO!!!!!", album: "迷跡波", durationSec: 309 }],
  ["jrsw233od5fwk3ttnbusawlpnzsxu5i7gi2tkh2tkrjecwjakneekrkq", { title: "Lemon", artist: "Kenshi Yonezu", album: "STRAY SHEEP", durationSec: 255 }],
  ["4wsjz2eivip6nge74wyzdzfzsdszxiq7gizdq", { title: "夜航", artist: "星屑乐团", album: "", durationSec: 228 }],
  ["inqwnq5jedyj7dvvd5bgc3ted4ytqma", { title: "Café 🎵", artist: "Band", album: "", durationSec: 180 }],
  ["jbqxe5linfvwcz3fd4pq", { title: "Haruhikage", artist: "", album: "", durationSec: 0 }],
  ["knxw4zzaiepuehy", { title: "Song A", artist: "B", album: "", durationSec: 0 }],
  ["knxw4zzaifbb6qq7", { title: "Song AB", artist: "B", album: "", durationSec: 0 }],
  ["knxw4zzaifbegh2cd4", { title: "Song ABC", artist: "B", album: "", durationSec: 0 }],
];

test("share codes match the app's, both ways and in either case", () => {
  for (const [code, meta] of VECTORS) {
    assert.equal(buildShareCode(meta), code);
    assert.deepEqual(parseShareCode(code), meta);
    assert.deepEqual(parseShareCode(code.toUpperCase()), meta);
  }
});

test("parseShareCode sanitizes fields and rejects malformed codes", () => {
  const dirty = parseShareCode(
    buildShareCode({ title: `a\nb https://evil.test/x${"长".repeat(90)}`, artist: "\u202eX", album: "c".repeat(90), durationSec: 999999 }),
  );
  assert.equal(dirty.title, "a b");
  assert.equal(dirty.artist, "X");
  assert.equal(dirty.album.length, 80);
  assert.equal(dirty.durationSec, 86400);
  const wide = { title: "🎵".repeat(80), artist: "🎵".repeat(60), album: "🎵".repeat(80), durationSec: 86400 };
  assert.deepEqual(parseShareCode(buildShareCode(wide)), wide);
  // Seconds are at most nine plain digits.
  for (const [code, sec] of [["kqpr6kzx", 0], ["kqpr6mjqgaydambqgayda", 0], ["kqpr6ojzhe4tsojzhe4q", 86400], ["kqpr6ny", 7], ["kqpr6ljx", 0]]) {
    assert.equal(parseShareCode(code).durationSec, sec, code);
  }
  // Titles with nothing left once cleaned: a bare "https://", a lone U+FEFF.
  assert.equal(parseShareCode("nb2hi4dthixs6hy7"), null);
  assert.equal(parseShareCode("56536hy7"), null);
  // A real U+FFFD is valid UTF-8.
  assert.equal(parseShareCode("mhx37pi7d4").title, "a\ufffd");

  // Outside the alphabet, impossible length, 1, 2 or 5 fields, no title, not UTF-8, too long.
  for (const bad of ["", "abc1", "jrsw233od4p", "jrsw-233", "mfrgg", "mepwe", "mepwehzrd5rr6za", "d54b6", "777b6hy", "a".repeat(1600)]) {
    assert.equal(parseShareCode(bad), null, bad);
  }
  assert.equal(parseShareCode(undefined), null);
});

test("/s/<code> serves one canonical page for text and QR links", async () => {
  const worker = createWorkerHandler({ cache: null });
  const [code, meta] = VECTORS[2];
  const canonical = `https://share.asuka-mujica.rei.ci/s/${code}`;
  for (const url of [canonical, `${canonical}/`, `HTTPS://SHARE.ASUKA-MUJICA.REI.CI/S/${code.toUpperCase()}`]) {
    const res = await worker.fetch(new Request(url));
    assert.equal(res.status, 200, url);
    const html = await res.text();
    assert.ok(html.includes(`<meta property="og:url" content="${canonical}">`));
    assert.ok(html.includes(`data-url="${canonical}"`));
    assert.ok(html.includes(`href="asuka-mujica://share/${code}"`));
    assert.ok(html.includes(meta.title));
  }
  const head = await worker.fetch(new Request(canonical, { method: "HEAD" }));
  assert.equal(head.status, 200);
  assert.equal(await head.text(), "");
  assert.equal((await worker.fetch(new Request("https://share.asuka-mujica.rei.ci/s/mfrgg", { method: "HEAD" }))).status, 400);
  // Deeper or lookalike paths aren't share pages.
  for (const path of [`/s/x/${code}`, `/q/${code}`, "/sitemap.xml"]) {
    assert.equal((await worker.fetch(new Request(`https://share.asuka-mujica.rei.ci${path}`))).status, 404, path);
  }
});
