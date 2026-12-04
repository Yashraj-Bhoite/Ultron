// Shared helpers: password check, JSON replies, fetch with timeout, signed state.
import crypto from "node:crypto";

export const env = (k, d = "") => (process.env[k] ?? d).toString().trim();

export function send(res, status, body) {
  res.statusCode = status;
  res.setHeader("Content-Type", "application/json; charset=utf-8");
  res.setHeader("Cache-Control", "no-store");
  res.end(JSON.stringify(body));
}

function same(a, b) {
  const x = crypto.createHash("sha256").update(String(a)).digest();
  const y = crypto.createHash("sha256").update(String(b)).digest();
  return crypto.timingSafeEqual(x, y);
}

// Every API call must carry the app password the owner set in Vercel (APP_PASSWORD).
export function authorized(req, res) {
  const pw = env("APP_PASSWORD");
  if (pw.length < 8) {
    send(res, 500, { error: "Set APP_PASSWORD (8+ characters) in Vercel settings first." });
    return false;
  }
  const given = req.headers["x-ultron-key"] || "";
  if (!given || !same(given, pw)) {
    send(res, 401, { error: "Wrong app password." });
    return false;
  }
  return true;
}

export async function fetchJson(url, opts = {}, ms = 20000) {
  const ctl = new AbortController();
  const t = setTimeout(() => ctl.abort(), ms);
  try {
    const r = await fetch(url, { ...opts, signal: ctl.signal });
    const text = await r.text();
    let data;
    try { data = text ? JSON.parse(text) : {}; } catch { data = { raw: text.slice(0, 500) }; }
    if (!r.ok) {
      const msg = data?.error?.message || data?.error_description || data?.message || data?.raw || r.statusText;
      const err = new Error(`${r.status} ${typeof msg === "string" ? msg : JSON.stringify(msg)}`.slice(0, 300));
      err.status = r.status;
      throw err;
    }
    return data;
  } finally {
    clearTimeout(t);
  }
}

// HMAC-signed, time-limited token (used as the OAuth "state").
export function signState(minutes = 10) {
  const exp = Date.now() + minutes * 60000;
  const sig = crypto.createHmac("sha256", env("APP_PASSWORD")).update(String(exp)).digest("hex").slice(0, 32);
  return `${exp}.${sig}`;
}

export function checkState(state) {
  const [exp, sig] = String(state || "").split(".");
  if (!exp || !sig || Number(exp) < Date.now()) return false;
  const want = crypto.createHmac("sha256", env("APP_PASSWORD")).update(exp).digest("hex").slice(0, 32);
  return same(sig, want);
}

export function publicUrl(req) {
  const fixed = env("PUBLIC_URL").replace(/\/$/, "");
  if (fixed) return fixed;
  const host = req.headers["x-forwarded-host"] || req.headers.host;
  return `https://${host}`;
}

export const clip = (s, n = 400) => String(s ?? "").replace(/\s+/g, " ").trim().slice(0, n);

export async function body(req) {
  if (req.body && typeof req.body === "object") return req.body;
  if (typeof req.body === "string") { try { return JSON.parse(req.body); } catch { return {}; } }
  let raw = "";
  for await (const chunk of req) raw += chunk;
  try { return raw ? JSON.parse(raw) : {}; } catch { return {}; }
}
