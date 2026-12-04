// Google sends the user back here after sign-in; we keep only the refresh token (in Supabase).
import { checkState, publicUrl } from "../lib/util.js";
import { exchangeCode } from "../lib/google.js";

const page = (res, msg) => {
  res.setHeader("Content-Type", "text/html; charset=utf-8");
  res.end(`<!doctype html><meta name=viewport content="width=device-width"><body style="font:18px system-ui;background:#05070d;color:#cfe8ff;padding:32px">
<p>${msg}</p><p><a style="color:#4fd1ff" href="/">Back to Ultron</a></p>`);
};

export default async function handler(req, res) {
  const { code, state, error } = req.query || {};
  if (error) return page(res, "Google sign-in was cancelled.");
  if (!checkState(state)) return page(res, "This sign-in link expired. Open Ultron and tap Connect Google again.");
  try {
    await exchangeCode(String(code), `${publicUrl(req)}/api/google-callback`);
    page(res, "Google connected. Ultron can now use your Gmail, Calendar and YouTube.");
  } catch (e) {
    page(res, `Couldn't connect Google: ${String(e.message).replace(/</g, "&lt;").slice(0, 200)}`);
  }
}
