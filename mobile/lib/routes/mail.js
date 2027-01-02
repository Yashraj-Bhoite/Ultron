// /api/mail: list or remove connected Gmail accounts, and prepare reply drafts for new mail.
import { authorized, send, body, clip } from "../util.js";
import * as G from "../google.js";
import { checkMail } from "../mail.js";

export default async function handler(req, res) {
  if (req.method !== "POST") return send(res, 405, { error: "POST only" });
  if (!authorized(req, res)) return;
  const { op = "check", email = "" } = await body(req);
  try {
    if (op === "remove") { await G.removeAccount(String(email)); return send(res, 200, { accounts: await G.accountList() }); }
    if (op === "accounts") return send(res, 200, { accounts: await G.accountList() });
    return send(res, 200, await checkMail());
  } catch (e) { send(res, 200, { error: clip(e.message, 200), drafts: [] }); }
}
