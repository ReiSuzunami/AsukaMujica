import test from "node:test";
import assert from "node:assert/strict";
import worker, { JamRoomSlot } from "../src/index.mjs";

// In-memory stand-in for Durable Object storage; outlives any one JamRoomSlot instance.
function makeStorage() {
  const data = new Map();
  return {
    data,
    alarmAt: null,
    async get(k) { return data.get(k); },
    async put(k, v) { data.set(k, structuredClone(v)); },
    async delete(k) { return data.delete(k); },
    async setAlarm(at) { this.alarmAt = at; },
    async deleteAlarm() { this.alarmAt = null; },
  };
}

function makeEnv(extra = {}) {
  const slots = new Map();
  const storages = new Map();
  return {
    STUN_URLS: "stun:stun.chat.bilibili.com:3478,stun:stun.hitv.com:3478,stun:stun.cloudflare.com:3478",
    TURN_TTL_SECONDS: "600",
    JAM_SLOTS: {
      idFromName(name) {
        return name;
      },
      get(id) {
        if (!storages.has(id)) storages.set(id, makeStorage());
        if (!slots.has(id)) slots.set(id, new JamRoomSlot({ storage: storages.get(id) }));
        return slots.get(id);
      },
      // Simulates eviction of an idle object: memory goes, storage stays.
      evictAll() { slots.clear(); },
      storageOf(id) { return storages.get(id); },
    },
    ...extra,
  };
}

const VALID_SLOT = "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789-_12345";

test("healthz returns ok and rejects non-GET", async () => {
  const env = makeEnv();
  const ok = await worker.fetch(new Request("https://jam.asuka-mujica.rei.ci/healthz"), env);
  assert.equal(ok.status, 200);
  const body = await ok.json();
  assert.equal(body.ok, true);
  assert.equal(body.service, "asuka-mujica-jam");

  const bad = await worker.fetch(new Request("https://jam.asuka-mujica.rei.ci/healthz", { method: "POST" }), env);
  assert.equal(bad.status, 405);
});

test("turn-creds validates slot and returns public STUN URLs by default", async () => {
  const env = makeEnv();
  const bad = await worker.fetch(new Request("https://jam.asuka-mujica.rei.ci/turn-creds?slot=bad", { method: "POST" }), env);
  assert.equal(bad.status, 400);

  const res = await worker.fetch(
    new Request(`https://jam.asuka-mujica.rei.ci/turn-creds?slot=${VALID_SLOT}`, { method: "POST" }),
    env,
  );
  assert.equal(res.status, 200);
  const data = await res.json();
  assert.deepEqual(data.urls, [
    "stun:stun.chat.bilibili.com:3478",
    "stun:stun.hitv.com:3478",
    "stun:stun.cloudflare.com:3478",
  ]);
  assert.equal(data.ttl, 600);
  assert.equal(res.headers.get("Cache-Control"), "no-store");
});

test("offer/answer long-poll delivers monotonic seq and wakes immediately on POST", async () => {
  const env = makeEnv();
  const offerUrl = `https://jam.asuka-mujica.rei.ci/slot/${VALID_SLOT}/offer`;
  const answerUrl = `https://jam.asuka-mujica.rei.ci/slot/${VALID_SLOT}/answer`;

  // Long-poll times out cleanly with 408 when nothing posted yet.
  const timedOut = await worker.fetch(new Request(`${offerUrl}?after=0&timeoutMs=40`), env);
  assert.equal(timedOut.status, 408);

  // Start guest long-poll BEFORE host posts offer.
  const waiting = worker.fetch(new Request(`${offerUrl}?after=0&timeoutMs=2000`), env);
  await new Promise((r) => setTimeout(r, 25));

  const payload = JSON.stringify({ ufrag: "u1", pwd: "p1", candidates: ["cand1"], offerSeq: 1 });
  const postRes = await worker.fetch(new Request(offerUrl, { method: "POST", body: payload }), env);
  assert.equal(postRes.status, 200);
  const postJson = await postRes.json();
  assert.ok(postJson.seq > 0);
  assert.equal(postRes.headers.get("X-LT-Seq"), String(postJson.seq));

  const got = await waiting;
  assert.equal(got.status, 200);
  assert.equal(got.headers.get("X-LT-Seq"), String(postJson.seq));
  assert.equal(await got.text(), payload);

  // Re-polling with the same seq times out cleanly instead of redelivering.
  const dup = await worker.fetch(new Request(`${offerUrl}?after=${postJson.seq}&timeoutMs=40`), env);
  assert.equal(dup.status, 408);

  // Second POST bumps seq monotonically and delivers fresh answer.
  const ansPayload = JSON.stringify({ ufrag: "u2", pwd: "p2", candidates: ["cand2"], offerSeq: postJson.seq });
  const ansPost = await worker.fetch(new Request(answerUrl, { method: "POST", body: ansPayload }), env);
  const ansJson = await ansPost.json();
  assert.ok(ansJson.seq > postJson.seq);
  const ansGet = await worker.fetch(new Request(`${answerUrl}?after=0&timeoutMs=200`), env);
  assert.equal(ansGet.status, 200);
  assert.equal(await ansGet.text(), ansPayload);
});

test("rejects malformed JSON, non-object JSON, and oversized bodies", async () => {
  const env = makeEnv();
  const offerUrl = `https://jam.asuka-mujica.rei.ci/slot/${VALID_SLOT}/offer`;

  const badJson = await worker.fetch(new Request(offerUrl, { method: "POST", body: "{broken" }), env);
  assert.equal(badJson.status, 400);

  const arrJson = await worker.fetch(new Request(offerUrl, { method: "POST", body: "[1,2,3]" }), env);
  assert.equal(arrJson.status, 400);

  const huge = await worker.fetch(new Request(offerUrl, { method: "POST", body: "a".repeat(20000) }), env);
  assert.equal(huge.status, 400);
});

test("short-code endpoint stores, returns, and deletes sealed payload", async () => {
  const env = makeEnv();
  const codeUrl = `https://jam.asuka-mujica.rei.ci/code/${VALID_SLOT}`;
  const missing = await worker.fetch(new Request(codeUrl), env);
  assert.equal(missing.status, 404);

  const sealed = JSON.stringify({ nonce: "abc123", ct: "opaque-ciphertext" });
  const put = await worker.fetch(new Request(codeUrl, { method: "POST", body: sealed }), env);
  assert.equal(put.status, 200);

  const got = await worker.fetch(new Request(codeUrl), env);
  assert.equal(got.status, 200);
  assert.equal(await got.text(), sealed);

  const del = await worker.fetch(new Request(codeUrl, { method: "DELETE" }), env);
  assert.equal(del.status, 200);
  const afterDel = await worker.fetch(new Request(codeUrl), env);
  assert.equal(afterDel.status, 404);
});

test("short codes survive object eviction, refuse overwrite, expire after 15 minutes", async () => {
  const env = makeEnv();
  const codeUrl = `https://jam.asuka-mujica.rei.ci/code/${VALID_SLOT}`;
  const sealed = JSON.stringify({ nonce: "n1", ct: "c1" });
  const put = await worker.fetch(new Request(codeUrl, { method: "POST", body: sealed }), env);
  assert.equal(put.status, 200);
  const storage = env.JAM_SLOTS.storageOf("code:" + VALID_SLOT);
  assert.ok(storage.alarmAt > Date.now() + 14 * 60 * 1000, "cleanup alarm set ~15 minutes out");

  env.JAM_SLOTS.evictAll();
  const afterEvict = await worker.fetch(new Request(codeUrl), env);
  assert.equal(afterEvict.status, 200);
  assert.equal(await afterEvict.text(), sealed);

  const clash = await worker.fetch(new Request(codeUrl, { method: "POST", body: JSON.stringify({ nonce: "n2", ct: "c2" }) }), env);
  assert.equal(clash.status, 409);
  const still = await worker.fetch(new Request(codeUrl), env);
  assert.equal(await still.text(), sealed);

  // Past the TTL the entry is gone (and the slot can be taken again); the alarm purges it too.
  storage.data.get("code").at -= 15 * 60 * 1000 + 1;
  const expired = await worker.fetch(new Request(codeUrl), env);
  assert.equal(expired.status, 404);
  assert.equal(storage.data.has("code"), false);
  const retake = await worker.fetch(new Request(codeUrl, { method: "POST", body: sealed }), env);
  assert.equal(retake.status, 200);
  storage.data.get("code").at -= 15 * 60 * 1000 + 1;
  await env.JAM_SLOTS.get("code:" + VALID_SLOT).alarm();
  assert.equal(storage.data.has("code"), false);

  const del = await worker.fetch(new Request(codeUrl, { method: "DELETE" }), env);
  assert.equal(del.status, 200);
  assert.equal(storage.alarmAt, null);
});

test("turn-creds picks UDP 3478 and TURNS 443 fallback from Cloudflare response", async () => {
  const origFetch = globalThis.fetch;
  globalThis.fetch = async () =>
    new Response(
      JSON.stringify({
        iceServers: {
          urls: [
            "stun:stun.cloudflare.com:3478",
            "turn:turn.cloudflare.com:53?transport=udp",
            "turn:turn.cloudflare.com:3478?transport=udp",
            "turn:turn.cloudflare.com:80?transport=tcp",
            "turns:turn.cloudflare.com:5349?transport=tcp",
            "turns:turn.cloudflare.com:443?transport=tcp",
          ],
          username: "u-cf",
          credential: "p-cf",
        },
      }),
      { status: 200, headers: { "Content-Type": "application/json" } },
    );
  try {
    const env = makeEnv({ CF_TURN_TOKEN_ID: "tok-id", CF_TURN_API_TOKEN: "tok-secret" });
    const res = await worker.fetch(
      new Request(`https://jam.asuka-mujica.rei.ci/turn-creds?slot=${VALID_SLOT}`, { method: "POST" }),
      env,
    );
    assert.equal(res.status, 200);
    const data = await res.json();
    assert.deepEqual(data.urls, [
      "stun:stun.chat.bilibili.com:3478",
      "stun:stun.hitv.com:3478",
      "stun:stun.cloudflare.com:3478",
      "turn:turn.cloudflare.com:3478?transport=udp",
      "turns:turn.cloudflare.com:443?transport=tcp",
    ]);
    assert.equal(data.username, "u-cf");
    assert.equal(data.password, "p-cf");
  } finally {
    globalThis.fetch = origFetch;
  }
});
