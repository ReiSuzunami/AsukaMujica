// Asuka Mujica Jam — Zero-dependency Cloudflare Worker signaling rendezvous
// for Listen Together (1v1 PQC mTLS P2P). Never sees roomSecret, tracks, or audio.

const SLOT_TTL_MS = 15 * 60 * 1000;
const CODE_TTL_MS = 15 * 60 * 1000;
const LONG_POLL_MS = 15 * 1000;
const MAX_BODY_BYTES = 16 * 1024;
const MAX_CODE_BYTES = 2 * 1024;
const SLOT_RE = /^[A-Za-z0-9_-]{16,80}$/;

const BASE_HEADERS = {
  "Cache-Control": "no-store",
  "X-Content-Type-Options": "nosniff",
  "X-Robots-Tag": "noindex, nofollow",
};

function jsonResp(data, status = 200, extraHeaders = {}) {
  return new Response(JSON.stringify(data), {
    status,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      ...BASE_HEADERS,
      ...extraHeaders,
    },
  });
}

function textResp(msg, status) {
  return new Response(msg, {
    status,
    headers: { "Content-Type": "text/plain; charset=utf-8", ...BASE_HEADERS },
  });
}

function parseStunUrls(raw) {
  const src = String(raw || "stun:stun.chat.bilibili.com:3478,stun:stun.hitv.com:3478,stun:stun.cloudflare.com:3478");
  return src
    .split(",")
    .map((s) => s.trim())
    .filter((s) => s.startsWith("stun:") || s.startsWith("turn:") || s.startsWith("turns:"));
}

async function fetchCloudflareTurn(env, ttlSeconds) {
  const tokenId = String(env.CF_TURN_TOKEN_ID || "").trim();
  const apiToken = String(env.CF_TURN_API_TOKEN || "").trim();
  if (!tokenId || !apiToken) return null;
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), 3000);
  try {
    const resp = await fetch(
      `https://rtc.live.cloudflare.com/v1/turn/keys/${encodeURIComponent(tokenId)}/credentials/generate-ice-servers`,
      {
        method: "POST",
        headers: {
          Authorization: `Bearer ${apiToken}`,
          "Content-Type": "application/json",
        },
        body: JSON.stringify({ ttl: ttlSeconds }),
        signal: controller.signal,
      },
    );
    if (!resp.ok) return null;
    const data = await resp.json();
    const servers = Array.isArray(data?.iceServers)
      ? data.iceServers
      : data?.iceServers
        ? [data.iceServers]
        : [];
    const udpTurn = [];
    const tlsTurn = [];
    let username = "";
    let password = "";
    for (const s of servers) {
      const list = Array.isArray(s?.urls) ? s.urls : s?.urls ? [s.urls] : [];
      for (const u of list) {
        if (typeof u !== "string") continue;
        if (u.startsWith("turn:") && !u.includes("transport=tcp")) {
          udpTurn.push(u);
          if (!username && typeof s.username === "string") username = s.username;
          if (!password && typeof s.credential === "string") password = s.credential;
        } else if (u.startsWith("turns:")) {
          tlsTurn.push(u);
          if (!username && typeof s.username === "string") username = s.username;
          if (!password && typeof s.credential === "string") password = s.credential;
        }
      }
    }
    // Prefer 1 UDP TURN (:3478 first) + 1 TLS-443 TURN fallback so pion/ice stays fast
    // without multiplying allocations across redundant ports (e.g. :5349 / :80).
    const pickedUdp = udpTurn.find((u) => /:3478(\?|$)/.test(u)) || udpTurn[0];
    const pickedTls = tlsTurn.find((u) => /:443(\?|$)/.test(u)) || tlsTurn[0];
    const picked = [pickedUdp, pickedTls].filter(Boolean);
    if (picked.length === 0) return null;
    return { urls: picked, username, password };
  } catch {
    return null;
  } finally {
    clearTimeout(timer);
  }
}

async function handleTurnCreds(request, env) {
  if (request.method !== "POST") return textResp("method not allowed", 405);
  const url = new URL(request.url);
  const slot = (url.searchParams.get("slot") || "").trim();
  if (!SLOT_RE.test(slot)) return textResp("invalid slot", 400);

  const ttlRaw = Number.parseInt(String(env.TURN_TTL_SECONDS || "600"), 10);
  const ttl = Number.isFinite(ttlRaw) ? Math.min(3600, Math.max(60, ttlRaw)) : 600;
  const urls = parseStunUrls(env.STUN_URLS);
  const turn = await fetchCloudflareTurn(env, ttl);
  if (turn) {
    return jsonResp({
      urls: [...urls, ...turn.urls],
      username: turn.username,
      password: turn.password,
      ttl,
    });
  }
  return jsonResp({ urls, username: "", password: "", ttl });
}

export class JamRoomSlot {
  constructor(ctx) {
    // Short codes live in Durable Object storage so an idle (evicted) object never loses them.
    this.ctx = ctx;
    this.lastSeq = 0;
    this.offer = "";
    this.offerSeq = 0;
    this.answer = "";
    this.answerSeq = 0;
    this.updatedAt = 0;
    this.waiters = new Set();
  }

  nextSeq() {
    const nowMicros = Date.now() * 1000;
    this.lastSeq = Math.max(this.lastSeq + 1, nowMicros);
    return this.lastSeq;
  }

  resetIfExpired() {
    if (this.updatedAt > 0 && Date.now() - this.updatedAt > SLOT_TTL_MS) {
      this.offer = "";
      this.offerSeq = 0;
      this.answer = "";
      this.answerSeq = 0;
      this.updatedAt = 0;
    }
  }

  wakeAll() {
    for (const resolve of this.waiters) resolve();
    this.waiters.clear();
  }

  // The live sealed code entry ({ body, at }), purging it once older than CODE_TTL_MS.
  async readCode() {
    const entry = await this.ctx.storage.get("code");
    if (!entry) return null;
    if (Date.now() - entry.at > CODE_TTL_MS) {
      await this.ctx.storage.delete("code");
      return null;
    }
    return entry;
  }

  async alarm() {
    const entry = await this.readCode();
    if (entry) await this.ctx.storage.setAlarm(entry.at + CODE_TTL_MS + 1000);
  }

  async fetch(request) {
    const url = new URL(request.url);
    if (url.pathname.startsWith("/code/")) {
      if (request.method === "POST") {
        // First writer keeps a live slot; a second POST never overwrites it.
        if (await this.readCode()) return textResp("slot taken", 409);
        const buf = await request.arrayBuffer();
        if (buf.byteLength === 0 || buf.byteLength > MAX_CODE_BYTES) return textResp("invalid body size", 400);
        const raw = new TextDecoder().decode(buf);
        try {
          const parsed = JSON.parse(raw);
          if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) return textResp("invalid json object", 400);
        } catch {
          return textResp("invalid json", 400);
        }
        const at = Date.now();
        await this.ctx.storage.put("code", { body: raw, at });
        await this.ctx.storage.setAlarm(at + CODE_TTL_MS + 1000);
        return jsonResp({ ok: true });
      }
      if (request.method === "GET") {
        const entry = await this.readCode();
        if (!entry) return textResp("not found", 404);
        return new Response(entry.body, {
          status: 200,
          headers: { "Content-Type": "application/json; charset=utf-8", ...BASE_HEADERS },
        });
      }
      if (request.method === "DELETE") {
        await this.ctx.storage.delete("code");
        await this.ctx.storage.deleteAlarm();
        return jsonResp({ ok: true });
      }
      return textResp("method not allowed", 405);
    }

    const kind = url.pathname.endsWith("/offer")
      ? "offer"
      : url.pathname.endsWith("/answer")
        ? "answer"
        : "";
    if (!kind) return textResp("not found", 404);

    this.resetIfExpired();

    if (request.method === "POST") {
      const buf = await request.arrayBuffer();
      if (buf.byteLength === 0 || buf.byteLength > MAX_BODY_BYTES) {
        return textResp("invalid body size", 400);
      }
      const raw = new TextDecoder().decode(buf);
      let parsed;
      try {
        parsed = JSON.parse(raw);
      } catch {
        return textResp("invalid json", 400);
      }
      if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
        return textResp("invalid json object", 400);
      }
      const seq = this.nextSeq();
      this.updatedAt = Date.now();
      if (kind === "offer") {
        this.offer = raw;
        this.offerSeq = seq;
      } else {
        this.answer = raw;
        this.answerSeq = seq;
      }
      this.wakeAll();
      return jsonResp({ seq }, 200, { "X-LT-Seq": String(seq) });
    }

    if (request.method === "GET") {
      const after = Number.parseInt(url.searchParams.get("after") || "0", 10) || 0;
      const pollRaw = Number.parseInt(url.searchParams.get("timeoutMs") || "", 10);
      const waitMs = Number.isFinite(pollRaw) ? Math.min(LONG_POLL_MS, Math.max(20, pollRaw)) : LONG_POLL_MS;
      const deadline = Date.now() + waitMs;

      while (true) {
        this.resetIfExpired();
        const body = kind === "offer" ? this.offer : this.answer;
        const seq = kind === "offer" ? this.offerSeq : this.answerSeq;
        if (body && seq !== after) {
          return new Response(body, {
            status: 200,
            headers: {
              "Content-Type": "application/json; charset=utf-8",
              "X-LT-Seq": String(seq),
              ...BASE_HEADERS,
            },
          });
        }
        const remaining = deadline - Date.now();
        if (remaining <= 0) return textResp("timeout", 408);

        await new Promise((resolve) => {
          let done = false;
          const finish = () => {
            if (done) return;
            done = true;
            clearTimeout(timer);
            this.waiters.delete(finish);
            resolve();
          };
          const timer = setTimeout(finish, remaining);
          this.waiters.add(finish);
          if (request.signal) {
            if (request.signal.aborted) finish();
            else request.signal.addEventListener("abort", finish, { once: true });
          }
        });
        if (request.signal?.aborted) return textResp("aborted", 499);
      }
    }

    return textResp("method not allowed", 405);
  }
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    const path = url.pathname;

    if (path === "/" || path === "/healthz") {
      if (request.method !== "GET" && request.method !== "HEAD") {
        return textResp("method not allowed", 405);
      }
      return jsonResp({ ok: true, service: "asuka-mujica-jam" });
    }

    if (path === "/turn-creds") {
      return handleTurnCreds(request, env);
    }

    const codeMatch = /^\/code\/([A-Za-z0-9_-]{16,80})$/.exec(path);
    if (codeMatch) {
      if (!env.JAM_SLOTS) return textResp("durable object binding missing", 500);
      const id = env.JAM_SLOTS.idFromName("code:" + codeMatch[1]);
      return env.JAM_SLOTS.get(id).fetch(request);
    }

    const m = /^\/slot\/([A-Za-z0-9_-]{16,80})\/(offer|answer)$/.exec(path);
    if (m) {
      if (!env.JAM_SLOTS) return textResp("durable object binding missing", 500);
      const id = env.JAM_SLOTS.idFromName(m[1]);
      const stub = env.JAM_SLOTS.get(id);
      return stub.fetch(request);
    }

    return textResp("not found", 404);
  },
};
