import { authorized, send, env } from "../lib/util.js";
import { geminiReady } from "../lib/gemini.js";
import { googleReady, connected } from "../lib/google.js";
import { igReady, igLoginReady, fbReady, tgReady } from "../lib/social.js";
import { cloudReady, memList } from "../lib/store.js";

export default async function handler(req, res) {
  if (!authorized(req, res)) return;
  let google = false, memories = null, memoryError = "";
  try { google = googleReady() && (await connected()); } catch (e) { memoryError = e.message; }
  try { memories = (await memList()).length; } catch (e) { memoryError = e.message; }
  send(res, 200, {
    owner: env("OWNER_NAME", "Yashraj"),
    gemini: geminiReady(),
    memory: cloudReady() ? "cloud" : "temporary",
    memories, memoryError: memoryError.slice(0, 200),
    googleApp: googleReady(), google,
    instagram: await igReady(), instagramApp: igLoginReady(), facebook: fbReady(), telegram: tgReady(),
  });
}
