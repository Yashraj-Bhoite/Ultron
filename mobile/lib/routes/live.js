// Live voice mode: hands the phone a short-lived token (the real API key never leaves the server),
// the live models to try in order, and Ultron's instructions + tools. Audio then flows phone <-> Gemini directly.
import { authorized, send, body, clip, env } from "../util.js";
import { liveSetup, liveTool } from "../brain.js";

const BASE = "https://generativelanguage.googleapis.com";
let cached = { at: 0, models: [] };

// Most natural first; each has its own free quota, so the rest are reserves for when one is used up.
const PREFER = [/^gemini-live-1(?!\d)/, /^gemini-4-live/, /^gemini-3\.8-live/, /native-audio/, /live/];
// These speak another protocol or do a different job (translation, transcription), so they can't be Ultron's voice.
const NOT_VOICE = /duplex|translate|transcribe|extended-thinking/;
export function orderLive(names) {
  const rank = (n) => PREFER.findIndex((p) => p.test(n));
  return names.filter((n) => /native-audio|live/.test(n) && !NOT_VOICE.test(n))
    .sort((a, b) => rank(a) - rank(b) || b.localeCompare(a, "en", { numeric: true }));
}

async function liveModels() {
  if (cached.models.length && Date.now() - cached.at < 6 * 3600000) return cached.models;
  try {
    const r = await fetch(`${BASE}/v1beta/models?pageSize=200`, { headers: { "x-goog-api-key": env("GEMINI_API_KEY") } });
    const j = await r.json();
    const names = (j.models || []).filter((m) => (m.supportedGenerationMethods || []).includes("bidiGenerateContent"))
      .map((m) => m.name.replace(/^models\//, ""));
    const order = orderLive(names);
    if (order.length) cached = { at: Date.now(), models: order };
  } catch { /* fall back below */ }
  return cached.models.length ? cached.models : ["gemini-2.5-flash-native-audio-preview-12-2025", "gemini-3.1-flash-live-preview"];
}

async function token() {
  const now = Date.now();
  const payload = JSON.stringify({ uses: 1, expireTime: new Date(now + 30 * 60000).toISOString(), newSessionExpireTime: new Date(now + 2 * 60000).toISOString() });
  let last = "";
  for (const v of ["v1alpha", "v1beta"]) {
    const r = await fetch(`${BASE}/${v}/auth_tokens`, { method: "POST", headers: { "Content-Type": "application/json", "x-goog-api-key": env("GEMINI_API_KEY") }, body: payload });
    const j = await r.json().catch(() => ({}));
    if (r.ok && j.name) return j.name;
    last = j?.error?.message || r.statusText;
  }
  throw new Error(`Live voice isn't available right now (${clip(last, 120)}).`);
}

export async function live(req, res) {
  if (req.method !== "POST") return send(res, 405, { error: "POST only" });
  if (!authorized(req, res)) return;
  const { prefs = {}, skip = [] } = await body(req);
  try {
    const [models, tok, setup] = await Promise.all([liveModels(), token(), liveSetup(prefs)]);
    const voice = ["Charon", "Orus", "Fenrir", "Puck"].includes(prefs.liveVoice) ? prefs.liveVoice : "Charon";
    send(res, 200, { token: tok, models: models.filter((m) => !skip.includes(m)), voice, ...setup });
  } catch (e) {
    send(res, 200, { error: clip(e.message, 200) });
  }
}

export async function tool(req, res) {
  if (req.method !== "POST") return send(res, 405, { error: "POST only" });
  if (!authorized(req, res)) return;
  const { name = "", args = {}, said = "", phone = null } = await body(req);
  send(res, 200, await liveTool(String(name), args, said, phone));
}
