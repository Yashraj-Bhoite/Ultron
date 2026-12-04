// Returns the Google sign-in link (the app opens it). Needs the app password.
import { authorized, send, signState, publicUrl } from "../lib/util.js";
import { authUrl, googleReady } from "../lib/google.js";

export default async function handler(req, res) {
  if (!authorized(req, res)) return;
  if (!googleReady()) return send(res, 400, { error: "Add GOOGLE_CLIENT_ID and GOOGLE_CLIENT_SECRET in Vercel first." });
  send(res, 200, { url: authUrl(`${publicUrl(req)}/api/google-callback`, signState()) });
}
