// Instagram sends you back here after sign-in; the long-lived token is kept in Supabase.
import { checkState, publicUrl } from "../lib/util.js";
import { igExchange } from "../lib/social.js";

const page = (res, msg) => {
  res.setHeader("Content-Type", "text/html; charset=utf-8");
  res.end(`<!doctype html><meta name=viewport content="width=device-width"><body style="font:17px system-ui;background:#03050a;color:#e6f6ff;padding:32px">
<p>${msg}</p><p><a style="color:#4fd1ff" href="/">Back to Ultron</a></p>`);
};

export default async function handler(req, res) {
  const { code, state, error_description: err } = req.query || {};
  if (err || !code) return page(res, "Instagram sign-in was cancelled.");
  if (!checkState(state)) return page(res, "This sign-in link expired. Open Ultron and tap Connect Instagram again.");
  try {
    await igExchange(String(code), `${publicUrl(req)}/api/ig-callback`);
    res.statusCode = 302; res.setHeader("Location", "/?instagram=1"); res.end();
  } catch (e) {
    page(res, `Couldn't connect Instagram: ${String(e.message).replace(/</g, "&lt;").slice(0, 200)}`);
  }
}
