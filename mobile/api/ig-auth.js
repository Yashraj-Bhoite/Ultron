// Returns the Instagram sign-in link (the app opens it). Needs the app password.
import { authorized, send, signState, publicUrl } from "../lib/util.js";
import { igAuthUrl, igLoginReady } from "../lib/social.js";

export default async function handler(req, res) {
  if (!authorized(req, res)) return;
  if (!igLoginReady()) return send(res, 400, { error: "Instagram app keys missing: add IG_APP_ID and IG_APP_SECRET in Vercel (see MOBILE_SETUP.md)." });
  send(res, 200, { url: igAuthUrl(`${publicUrl(req)}/api/ig-callback`, signState()) });
}
