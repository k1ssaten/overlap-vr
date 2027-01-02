import { validArchive } from "./archive.js";

const day = 86400, retention = 90 * day;
const maxHeader = 16384, maxZIP = 20 << 20;
const alphabet = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ";
const encoder = new TextEncoder();
const decoder = new TextDecoder("utf-8", { fatal: true });
const now = () => Math.floor(Date.now() / 1000);
const ready = env => /^[a-f0-9]{64}$/.test(env.ADMIN_KEY) && /^[a-f0-9]{64}$/.test(env.QUOTA_KEY);
const reply = (status, data) => new Response(data ? JSON.stringify(data) : null, {
  status, headers: { "Content-Type": "application/json", "Cache-Control": "no-store" }
});

function parse(bytes) {
  if (bytes.length < 2) return;
  const length = (bytes[0] << 8) | bytes[1];
  if (length > maxHeader || length + 2 > bytes.length) return;
  const meta = JSON.parse(decoder.decode(bytes.subarray(2, 2 + length)));
  if (!meta || typeof meta !== "object" || Array.isArray(meta)) return;
  const { app, text, contact, version, system, failure } = meta;
  const diagnostics = version !== undefined;
  if (Object.keys(meta).length !== (diagnostics ? 6 : 3) ||
      typeof app !== "string" || !/^[a-zA-Z0-9][a-zA-Z0-9._-]{0,47}$/.test(app) ||
      typeof text !== "string" || !text.trim() || [...text].length > 2000 ||
      typeof contact !== "string" || [...contact].length > 200 ||
      !text.isWellFormed() || !contact.isWellFormed()) return;
  if (diagnostics && ![version, system, failure].every(s =>
    typeof s === "string" && /^[A-Za-z0-9 ._+-]{0,48}$/.test(s))) return;
  const zip = bytes.subarray(2 + length);
  if (zip.length > maxZIP) return 413;
  if (!validArchive(zip, diagnostics)) return;
  return { app, version: version || "", system: system || "", failure: failure || "" };
}

function hex(buffer) {
  return Array.from(new Uint8Array(buffer), b => b.toString(16).padStart(2, "0")).join("");
}

// Keep IPv4 addresses separate. Use the first four 16-bit groups of each IPv6 address.
function quotaNetwork(ip) {
  if (!ip.includes(":")) return ip;
  const host = new URL(`http://[${ip}]`).hostname.slice(1, -1);
  const [start, end] = host.split("::");
  const left = start ? start.split(":") : [];
  const right = end ? end.split(":") : [];
  const zeros = Array(8 - left.length - right.length).fill("0");
  return left.concat(zeros, right).slice(0, 4).join(":") + "::/64";
}

// One SQLite statement charges both counters, or neither, including at the last slot.
async function admit(env, ip, size, today) {
  const key = await crypto.subtle.importKey("raw", encoder.encode(env.QUOTA_KEY),
    { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
  const bucket = hex(await crypto.subtle.sign("HMAC", key, encoder.encode(`${today}/${quotaNetwork(ip)}`)));
  const result = await env.DB.prepare(`
    INSERT INTO quota(day, bucket, n, bytes)
    SELECT ?1, name, 1, ?3 FROM (SELECT '' AS name UNION ALL SELECT ?2)
    WHERE NOT EXISTS (
      SELECT 1 FROM quota WHERE day = ?1 AND bucket IN ('', ?2) AND
      ((bucket = '' AND (n >= 400 OR bytes + ?3 > 1073741824)) OR (bucket = ?2 AND n >= 20))
    )
    ON CONFLICT(day, bucket) DO UPDATE SET n = n + 1, bytes = bytes + excluded.bytes
    RETURNING n`).bind(today, bucket, size).all();
  return result.results.length === 2;
}

async function submit(request, env) {
  const id = request.headers.get("X-Draft-ID");
  const ip = request.headers.get("CF-Connecting-IP");
  if (!ip || !ready(env)) return reply(503);
  if (!id || !/^[0-9a-f]{32}$/.test(id) || request.headers.has("Content-Encoding") ||
      request.headers.get("Content-Type") !== "application/vnd.feedback.v1") return reply(400);
  const size = Number(request.headers.get("Content-Length"));
  if (!Number.isSafeInteger(size) || size < 2) return reply(400);
  if (size > 2 + maxHeader + maxZIP) return reply(413);
  const data = new Uint8Array(await request.arrayBuffer());
  if (data.length !== size) return reply(400);
  let fields;
  try {
    fields = parse(data);
  } catch (e) {
    if (!(e instanceof SyntaxError || e instanceof TypeError)) throw e;
  }
  if (!fields) return reply(400);
  if (fields === 413) return reply(413);

  const draft = hex(await crypto.subtle.digest("SHA-256", encoder.encode(fields.app + "/" + id)));
  const db = env.DB;
  const find = db.prepare("SELECT number, object, status, created FROM reports WHERE draft = ?").bind(draft);
  const time = now();
  let row = await find.first();
  if (row && row.created <= time - retention) return reply(409);
  if (row && row.status !== "pending") return reply(200, { number: row.number });
  if (!await admit(env, ip, size, Math.floor(time / day))) return reply(429);

  // A collision on the short number fails closed. A retry draws a new number.
  if (!row) {
    const number = Array.from(crypto.getRandomValues(new Uint8Array(7)), b => alphabet[b % 32]).join("");
    const results = await db.batch([
      db.prepare(`INSERT INTO reports(number, draft, object, created) VALUES (?, ?, ?, ?)
                  ON CONFLICT(draft) DO NOTHING`).bind(number, draft, crypto.randomUUID(), time),
      find
    ]);
    row = results[1].results[0];
    if (row.status !== "pending") return reply(200, { number: row.number });
  }

  // If a previous request stopped between R2 and D1, publish the original object's fields.
  const object = await env.FILES.put(row.object, data, {
    onlyIf: new Headers({ "If-None-Match": "*" }), customMetadata: fields
  }) || await env.FILES.head(row.object);
  if (!object) return reply(503);
  const { app, version, system, failure } = object.customMetadata;
  const saved = await db.prepare(`UPDATE reports SET app=?, version=?, system=?, failure=?, bytes=?,
    status=CASE WHEN status='pending' THEN 'new' ELSE status END WHERE object=? RETURNING number`)
    .bind(app, version, system, failure, object.size, row.object).first();
  if (!saved) {
    await env.FILES.delete(row.object);
    return reply(409);
  }
  return reply(200, saved);
}

function authorized(request, env) {
  if (!env.ADMIN_KEY || env.ADMIN_KEY.length < 32) return false;
  const token = encoder.encode(request.headers.get("Authorization") || "");
  const expected = encoder.encode("Bearer " + env.ADMIN_KEY);
  return token.length === expected.length && crypto.subtle.timingSafeEqual(token, expected);
}

async function admin(request, url, env) {
  if (!authorized(request, env)) return reply(404);
  const cutoff = now() - retention;
  const db = env.DB;
  if (url.pathname === "/admin" && request.method === "GET") {
    const before = Number(url.searchParams.get("before") ?? Number.MAX_SAFE_INTEGER);
    if (!Number.isSafeInteger(before) || before < 1) return reply(400);
    const { results } = await db.prepare(`SELECT id, number, created, status, app, version, system, failure, bytes
      FROM reports WHERE id < ? AND created > ? AND status != 'pending' ORDER BY id DESC LIMIT 200`)
      .bind(before, cutoff).all();
    return reply(200, results);
  }
  const match = /^\/admin\/([2-9A-HJ-NP-Z]{7})(\/done)?$/.exec(url.pathname);
  if (!match) return reply(404);
  const row = await db.prepare("SELECT object FROM reports WHERE number=? AND created>? AND status!='pending'")
    .bind(match[1], cutoff).first();
  if (!row) return reply(404);
  if (match[2]) {
    if (request.method !== "POST") return reply(404);
    await db.prepare("UPDATE reports SET status='done' WHERE object=?").bind(row.object).run();
    return reply(204);
  }
  if (request.method === "DELETE") {
    await env.FILES.delete(row.object);
    await db.prepare("DELETE FROM reports WHERE object=?").bind(row.object).run();
    return reply(204);
  }
  if (request.method !== "GET") return reply(404);
  const object = await env.FILES.get(row.object);
  if (!object) return reply(404);
  return new Response(object.body, { headers: {
    "Content-Type": "application/octet-stream", "Content-Disposition": "attachment",
    "X-Content-Type-Options": "nosniff", "Cache-Control": "no-store"
  } });
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (url.protocol !== "https:" || request.headers.has("Origin")) return reply(404);
    try {
      if (url.pathname === "/health" && request.method === "GET") return reply(ready(env) ? 204 : 503);
      if (url.pathname === "/v1/feedback" && request.method === "POST") return await submit(request, env);
      if (url.pathname === "/admin" || url.pathname.startsWith("/admin/")) return await admin(request, url, env);
      return reply(404);
    } catch {
      // No request body, address, credential or storage error in logs or responses.
      return reply(503);
    }
  },

  async scheduled(event, env) {
    const time = now();
    await env.DB.batch([
      env.DB.prepare("DELETE FROM quota WHERE day < ?").bind(Math.floor(time / day)),
      env.DB.prepare("DELETE FROM reports WHERE created <= ?").bind(time - retention)
    ]);
  }
};
