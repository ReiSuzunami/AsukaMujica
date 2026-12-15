import assert from "node:assert/strict";
import test from "node:test";
import { renderFallbackHtml, renderLandingHtml } from "../src/render.mjs";

const base = {
  code: "abc",
  canonicalSelfUrl: "https://share.example/s/abc",
  baseUrl: "https://share.example",
  downloadUrl: "https://github.com/ReiSuzunami/AsukaMujica/releases/latest",
};
const track = { ...base, title: "T", artist: "A", album: "Album", durationSec: 61, isAndroid: true, isWeChat: false };

test("the page reads from its left edge, not down a center line", () => {
  for (const html of [renderLandingHtml(track), renderFallbackHtml({ ...base, message: "m" })]) {
    assert.ok(!/text-align:\s*center/.test(html));
    assert.ok(html.includes('<section class="track">'));
  }
  // The duration ends the artist's line, with or without an album (a QR link has none).
  const line = /<div class="byline"><p class="artist">A<\/p><span class="time">1m01s<\/span><\/div>/;
  assert.match(renderLandingHtml(track), line);
  assert.match(renderLandingHtml({ ...track, album: "" }), line);
});

test("only a real cover tints the page", () => {
  assert.ok(!renderLandingHtml(track).includes('class="backdrop"'));
  assert.ok(renderLandingHtml({ ...track, coverUrl: "https://i.scdn.co/image/x" }).includes('class="backdrop"'));
});
