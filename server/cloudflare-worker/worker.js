/**
 * Cloudflare Worker для централизованной HWID-авторизации AI Helper.
 *
 * Требуемые привязки и секреты (задаются в панели Cloudflare или через `wrangler secret put`):
 * - KV namespace binding: `AUTH_KV`
 * - Secret: `ADMIN_TOKEN`  — длинный случайный токен (например, `openssl rand -hex 32`)
 * - Secret: `OWNER_HWID`   — 64-символьный hex SHA-256 HWID вашего ПК (из мода -> «Копировать HWID»)
 *
 * Пароль, токены устройств (только их SHA-256) и HWID хранятся в KV.
 * Исходный пароль нигде не сохраняется — только PBKDF2-SHA256 с уникальной солью.
 */

const HWID_RE = /^[a-f0-9]{64}$/;
const TOKEN_RE = /^[a-f0-9]{64}$/;
const MAX_BODY_BYTES = 4096;
const PBKDF2_ITER = 100000;
const RATE_LIMIT_MAX = 5;
const RATE_LIMIT_TTL_SEC = 900; // 15 минут

const enc = new TextEncoder();

export default {
  async fetch(request, env) {
    try {
      const url = new URL(request.url);
      const path = url.pathname.replace(/\/+$/, "") || "/";

      if (request.method === "OPTIONS") {
        return new Response(null, { status: 204, headers: baseHeaders() });
      }

      if (request.method === "GET" && path === "/health") {
        const configured = Boolean(env.AUTH_KV && env.ADMIN_TOKEN && env.OWNER_HWID);
        return json({ ok: true, configured });
      }

      if (!env.AUTH_KV || !env.ADMIN_TOKEN || !env.OWNER_HWID) {
        return json({ ok: false, error: "server_not_configured" }, 503);
      }

      const ownerHwid = String(env.OWNER_HWID).trim().toLowerCase();
      if (!HWID_RE.test(ownerHwid)) {
        return json({ ok: false, error: "invalid_owner_hwid_config" }, 503);
      }

      if (request.method !== "POST") {
        return json({ ok: false, error: "method_not_allowed" }, 405);
      }

      const body = await readJson(request);
      if (!body || typeof body !== "object") {
        return json({ ok: false, error: "invalid_json" }, 400);
      }

      const ip = request.headers.get("CF-Connecting-IP") || "unknown";

      // ---------------- публичные маршруты (клиент мода) ----------------
      if (path === "/check") {
        return await handleCheck(request, env, body, ownerHwid);
      }
      if (path === "/unlock") {
        return await handleUnlock(env, body, ip, ownerHwid);
      }

      // ---------------- маршруты владельца (ADMIN_TOKEN + OWNER_HWID) ----------------
      if (path.startsWith("/admin/")) {
        const rlKey = `rl_adm:${ip}`;
        const blocked = await checkRateLimit(env.AUTH_KV, rlKey);
        if (blocked) {
          return json({ ok: false, error: "rate_limited", retryAfter: RATE_LIMIT_TTL_SEC }, 429);
        }

        const reqToken = (request.headers.get("X-Admin-Token") || "").trim();
        const reqHwid = (request.headers.get("X-Owner-Hwid") || "").trim().toLowerCase();
        const tokenOk = timingSafeEqual(reqToken, String(env.ADMIN_TOKEN).trim());
        const hwidOk = HWID_RE.test(reqHwid) && timingSafeEqual(reqHwid, ownerHwid);

        if (!tokenOk || !hwidOk) {
          await bumpRateLimit(env.AUTH_KV, rlKey);
          return json({ ok: false, error: "forbidden" }, 403);
        }
        await env.AUTH_KV.delete(rlKey);

        if (path === "/admin/status") return await handleAdminStatus(env);
        if (path === "/admin/password") return await handleAdminPassword(env, body, ownerHwid);
        if (path === "/admin/devices") return await handleAdminDevices(env, ownerHwid);
        if (path === "/admin/device/revoke") return await handleAdminRevoke(env, body, ownerHwid);
        if (path === "/admin/device/ban") return await handleAdminBan(env, body, ownerHwid);
        if (path === "/admin/revoke-all") return await handleAdminRevokeAll(env, ownerHwid);
        return json({ ok: false, error: "not_found" }, 404);
      }

      return json({ ok: false, error: "not_found" }, 404);
    } catch (err) {
      return json({ ok: false, error: "internal_error" }, 500);
    }
  },
};

async function handleCheck(request, env, body, ownerHwid) {
  const hwid = cleanHwid(body.hwid);
  if (!hwid) return json({ ok: false, approved: false, reason: "invalid_hwid" }, 400);

  const reqToken = String(body.token || "").trim().toLowerCase();
  const adminHdr = (request.headers.get("X-Admin-Token") || "").trim();
  const isOwner =
    timingSafeEqual(hwid, ownerHwid) &&
    adminHdr.length > 0 &&
    timingSafeEqual(adminHdr, String(env.ADMIN_TOKEN).trim());

  const pw = await getJson(env.AUTH_KV, "password");
  const passwordSet = Boolean(pw && pw.hash && pw.salt);
  const minEpoch = pw && Number.isInteger(pw.minEpoch) ? pw.minEpoch : 1;

  if (!passwordSet) {
    return json({
      ok: true,
      approved: false,
      owner: isOwner,
      reason: "password_not_set",
      epoch: minEpoch,
      passwordSet: false,
    });
  }

  const device = await getJson(env.AUTH_KV, `device:${hwid}`);
  if (device && device.banned) {
    return json({
      ok: true,
      approved: false,
      owner: false,
      reason: "banned",
      epoch: minEpoch,
      passwordSet: true,
    });
  }

  if (!device || !device.tokenHash || !TOKEN_RE.test(reqToken)) {
    return json({
      ok: true,
      approved: false,
      owner: isOwner,
      reason: "unregistered",
      epoch: minEpoch,
      passwordSet: true,
    });
  }

  const presentedHash = await sha256Hex(reqToken);
  if (!timingSafeEqual(presentedHash, String(device.tokenHash))) {
    return json({
      ok: true,
      approved: false,
      owner: isOwner,
      reason: "revoked",
      epoch: minEpoch,
      passwordSet: true,
    });
  }

  const devEpoch = Number.isInteger(device.epoch) ? device.epoch : 0;
  if (devEpoch < minEpoch && !timingSafeEqual(hwid, ownerHwid)) {
    return json({
      ok: true,
      approved: false,
      owner: false,
      reason: "epoch_mismatch",
      epoch: minEpoch,
      passwordSet: true,
    });
  }

  // Обновляем lastSeen не чаще чем раз в 5 минут, чтобы экономить лимиты KV.
  const nowMs = Date.now();
  const prevMs = Date.parse(device.lastSeen || "") || 0;
  if (nowMs - prevMs > 5 * 60 * 1000) {
    device.lastSeen = new Date(nowMs).toISOString();
    device.version = cleanText(body.version, 24) || device.version || "";
    device.label = cleanText(body.label, 32) || device.label || "";
    if (timingSafeEqual(hwid, ownerHwid) && devEpoch < minEpoch) device.epoch = minEpoch;
    await env.AUTH_KV.put(`device:${hwid}`, JSON.stringify(device));
  }

  return json({
    ok: true,
    approved: true,
    owner: isOwner,
    reason: "ok",
    epoch: minEpoch,
    passwordSet: true,
  });
}

async function handleUnlock(env, body, ip, ownerHwid) {
  const hwid = cleanHwid(body.hwid);
  if (!hwid) return json({ ok: false, approved: false, error: "invalid_hwid" }, 400);

  const password = typeof body.password === "string" ? body.password : "";
  if (password.length === 0 || password.length > 128) {
    return json({ ok: false, approved: false, error: "wrong_password" }, 400);
  }

  const rlIpKey = `rl_ip:${ip}`;
  const rlHwKey = `rl_hwid:${hwid}`;
  if ((await checkRateLimit(env.AUTH_KV, rlIpKey)) || (await checkRateLimit(env.AUTH_KV, rlHwKey))) {
    return json({ ok: false, approved: false, error: "rate_limited", retryAfter: RATE_LIMIT_TTL_SEC }, 429);
  }

  const existing = await getJson(env.AUTH_KV, `device:${hwid}`);
  if (existing && existing.banned) {
    return json({ ok: false, approved: false, error: "banned" }, 403);
  }

  const pw = await getJson(env.AUTH_KV, "password");
  if (!pw || !pw.hash || !pw.salt) {
    return json({ ok: false, approved: false, error: "password_not_set" }, 503);
  }

  const derived = await pbkdf2Hex(password, pw.salt, pw.iter || PBKDF2_ITER);
  if (!timingSafeEqual(derived, String(pw.hash))) {
    const ipCount = await bumpRateLimit(env.AUTH_KV, rlIpKey);
    const hwCount = await bumpRateLimit(env.AUTH_KV, rlHwKey);
    const remaining = Math.max(0, RATE_LIMIT_MAX - Math.max(ipCount, hwCount));
    return json({ ok: false, approved: false, error: "wrong_password", remaining }, 403);
  }

  await env.AUTH_KV.delete(rlHwKey);

  const nowIso = new Date().toISOString();
  const token = randomHex(32);
  const tokenHash = await sha256Hex(token);
  const minEpoch = Number.isInteger(pw.minEpoch) ? pw.minEpoch : 1;

  const device = {
    hwid,
    label: cleanText(body.label, 32) || (existing && existing.label) || "PC",
    version: cleanText(body.version, 24) || "",
    tokenHash,
    approvedAt: (existing && existing.approvedAt) || nowIso,
    lastSeen: nowIso,
    epoch: minEpoch,
    banned: false,
    isOwner: timingSafeEqual(hwid, ownerHwid),
  };
  await env.AUTH_KV.put(`device:${hwid}`, JSON.stringify(device));

  return json({ ok: true, approved: true, token, epoch: minEpoch });
}

async function handleAdminStatus(env) {
  const pw = await getJson(env.AUTH_KV, "password");
  const list = await env.AUTH_KV.list({ prefix: "device:" });
  return json({
    ok: true,
    passwordSet: Boolean(pw && pw.hash && pw.salt),
    epoch: pw && Number.isInteger(pw.minEpoch) ? pw.minEpoch : 1,
    updatedAt: (pw && pw.updatedAt) || "",
    deviceCount: list.keys.length,
  });
}

async function handleAdminPassword(env, body, ownerHwid) {
  const newPassword = typeof body.newPassword === "string" ? body.newPassword : "";
  if (newPassword.length < 6 || newPassword.length > 128) {
    return json({ ok: false, error: "weak_password" }, 400);
  }
  const revokeAll = Boolean(body.revokeAll);
  const prev = await getJson(env.AUTH_KV, "password");
  const prevEpoch = prev && Number.isInteger(prev.minEpoch) ? prev.minEpoch : 1;
  const minEpoch = revokeAll ? prevEpoch + 1 : prevEpoch;
  const salt = randomHex(16);
  const hash = await pbkdf2Hex(newPassword, salt, PBKDF2_ITER);
  const updatedAt = new Date().toISOString();

  await env.AUTH_KV.put(
    "password",
    JSON.stringify({ algo: "pbkdf2-sha256", iter: PBKDF2_ITER, salt, hash, minEpoch, updatedAt })
  );

  // Держим ПК владельца актуальным при сбросе остальных устройств.
  const ownerDev = await getJson(env.AUTH_KV, `device:${ownerHwid}`);
  if (ownerDev) {
    ownerDev.epoch = minEpoch;
    ownerDev.lastSeen = updatedAt;
    await env.AUTH_KV.put(`device:${ownerHwid}`, JSON.stringify(ownerDev));
  }

  return json({ ok: true, epoch: minEpoch, revokedAll: revokeAll, updatedAt });
}

async function handleAdminDevices(env, ownerHwid) {
  const pw = await getJson(env.AUTH_KV, "password");
  const minEpoch = pw && Number.isInteger(pw.minEpoch) ? pw.minEpoch : 1;
  const list = await env.AUTH_KV.list({ prefix: "device:" });
  const devices = [];
  for (const k of list.keys.slice(0, 200)) {
    const d = await getJson(env.AUTH_KV, k.name);
    if (!d || !d.hwid) continue;
    const isOwner = timingSafeEqual(String(d.hwid), ownerHwid);
    const devEpoch = Number.isInteger(d.epoch) ? d.epoch : 0;
    devices.push({
      hwid: d.hwid,
      label: d.label || "PC",
      version: d.version || "",
      approvedAt: d.approvedAt || "",
      lastSeen: d.lastSeen || "",
      epoch: devEpoch,
      active: !d.banned && (isOwner || devEpoch >= minEpoch) && Boolean(d.tokenHash),
      banned: Boolean(d.banned),
      isOwner,
    });
  }
  devices.sort((a, b) => String(b.lastSeen).localeCompare(String(a.lastSeen)));
  return json({ ok: true, epoch: minEpoch, devices });
}

async function handleAdminRevoke(env, body, ownerHwid) {
  const hwid = cleanHwid(body.hwid);
  if (!hwid) return json({ ok: false, error: "invalid_hwid" }, 400);
  if (timingSafeEqual(hwid, ownerHwid)) {
    return json({ ok: false, error: "cannot_revoke_owner" }, 400);
  }
  await env.AUTH_KV.delete(`device:${hwid}`);
  return json({ ok: true, hwid });
}

async function handleAdminBan(env, body, ownerHwid) {
  const hwid = cleanHwid(body.hwid);
  if (!hwid) return json({ ok: false, error: "invalid_hwid" }, 400);
  if (timingSafeEqual(hwid, ownerHwid)) {
    return json({ ok: false, error: "cannot_ban_owner" }, 400);
  }
  const banned = Boolean(body.banned);
  const existing = (await getJson(env.AUTH_KV, `device:${hwid}`)) || {
    hwid,
    label: "PC",
    version: "",
    approvedAt: "",
    lastSeen: new Date().toISOString(),
    epoch: 0,
  };
  existing.banned = banned;
  if (banned) existing.tokenHash = "";
  await env.AUTH_KV.put(`device:${hwid}`, JSON.stringify(existing));
  return json({ ok: true, hwid, banned });
}

async function handleAdminRevokeAll(env, ownerHwid) {
  const pw = await getJson(env.AUTH_KV, "password");
  if (!pw || !pw.hash || !pw.salt) {
    return json({ ok: false, error: "password_not_set" }, 400);
  }
  pw.minEpoch = (Number.isInteger(pw.minEpoch) ? pw.minEpoch : 1) + 1;
  pw.updatedAt = new Date().toISOString();
  await env.AUTH_KV.put("password", JSON.stringify(pw));

  const ownerDev = await getJson(env.AUTH_KV, `device:${ownerHwid}`);
  if (ownerDev) {
    ownerDev.epoch = pw.minEpoch;
    ownerDev.lastSeen = pw.updatedAt;
    await env.AUTH_KV.put(`device:${ownerHwid}`, JSON.stringify(ownerDev));
  }
  return json({ ok: true, epoch: pw.minEpoch });
}

// ------------------------------------------------------------------ helpers

function baseHeaders() {
  return {
    "Content-Type": "application/json; charset=utf-8",
    "Cache-Control": "no-store",
    "X-Content-Type-Options": "nosniff",
  };
}

function json(data, status = 200) {
  return new Response(JSON.stringify(data), { status, headers: baseHeaders() });
}

async function readJson(request) {
  const len = Number(request.headers.get("content-length") || "0");
  if (len > MAX_BODY_BYTES) return null;
  const text = await request.text();
  if (text.length > MAX_BODY_BYTES) return null;
  try {
    return JSON.parse(text);
  } catch {
    return null;
  }
}

async function getJson(kv, key) {
  const raw = await kv.get(key);
  if (!raw) return null;
  try {
    return JSON.parse(raw);
  } catch {
    return null;
  }
}

async function checkRateLimit(kv, key) {
  const raw = await kv.get(key);
  const count = raw ? parseInt(raw, 10) || 0 : 0;
  return count >= RATE_LIMIT_MAX;
}

async function bumpRateLimit(kv, key) {
  const raw = await kv.get(key);
  const next = (raw ? parseInt(raw, 10) || 0 : 0) + 1;
  await kv.put(key, String(next), { expirationTtl: RATE_LIMIT_TTL_SEC });
  return next;
}

function cleanHwid(raw) {
  const s = String(raw || "").trim().toLowerCase();
  return HWID_RE.test(s) ? s : null;
}

function cleanText(raw, maxLen) {
  return String(raw || "").replace(/[\u0000-\u001f\u007f]/g, "").trim().slice(0, maxLen);
}

function randomHex(bytes) {
  const buf = new Uint8Array(bytes);
  crypto.getRandomValues(buf);
  return toHex(buf);
}

async function sha256Hex(str) {
  const buf = await crypto.subtle.digest("SHA-256", enc.encode(str));
  return toHex(new Uint8Array(buf));
}

async function pbkdf2Hex(password, saltHex, iterations) {
  const keyMat = await crypto.subtle.importKey("raw", enc.encode(password), "PBKDF2", false, ["deriveBits"]);
  const salt = fromHex(saltHex);
  const bits = await crypto.subtle.deriveBits(
    { name: "PBKDF2", hash: "SHA-256", salt, iterations },
    keyMat,
    256
  );
  return toHex(new Uint8Array(bits));
}

function timingSafeEqual(a, b) {
  const ba = enc.encode(String(a || ""));
  const bb = enc.encode(String(b || ""));
  const max = Math.max(ba.length, bb.length);
  let diff = ba.length ^ bb.length;
  for (let i = 0; i < max; i++) {
    diff |= (ba[i] || 0) ^ (bb[i] || 0);
  }
  return diff === 0;
}

function toHex(bytes) {
  let out = "";
  for (let i = 0; i < bytes.length; i++) out += bytes[i].toString(16).padStart(2, "0");
  return out;
}

function fromHex(hex) {
  const clean = String(hex || "").trim();
  const len = Math.floor(clean.length / 2);
  const out = new Uint8Array(len);
  for (let i = 0; i < len; i++) out[i] = parseInt(clean.slice(i * 2, i * 2 + 2), 16);
  return out;
}
