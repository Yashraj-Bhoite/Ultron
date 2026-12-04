import { authorized, send, body, clip } from "../lib/util.js";
import { chat } from "../lib/brain.js";

export const config = { maxDuration: 60 };

export default async function handler(req, res) {
  if (req.method !== "POST") return send(res, 405, { error: "POST only" });
  if (!authorized(req, res)) return;
  const { message = "", history = [], prefs = {}, phone = null } = await body(req);
  if (!String(message).trim()) return send(res, 400, { error: "Say something first." });
  try {
    send(res, 200, await chat(String(message), Array.isArray(history) ? history : [], prefs && typeof prefs === "object" ? prefs : {}, phone && typeof phone === "object" ? phone : null));
  } catch (e) {
    send(res, 200, { reply: clip(e.message, 300), actions: [], confirm: null, error: true });
  }
}
