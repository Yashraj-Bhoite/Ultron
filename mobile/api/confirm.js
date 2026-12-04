import { authorized, send, body } from "../lib/util.js";
import { confirmAction } from "../lib/brain.js";

export default async function handler(req, res) {
  if (req.method !== "POST") return send(res, 405, { error: "POST only" });
  if (!authorized(req, res)) return;
  const { id = "", ok = false } = await body(req);
  const out = await confirmAction(String(id), ok === true);
  send(res, 200, typeof out === "string" ? { reply: out } : out);
}
