// One serverless function for several small AI routes (the free Vercel plan allows 12 functions).
// /api/vision, /api/translate and /api/models are rewritten here by vercel.json.
import { send } from "../lib/util.js";
import vision from "../lib/routes/vision.js";
import translate from "../lib/routes/translate.js";
import models from "../lib/routes/models.js";
import grammar from "../lib/routes/grammar.js";
import agent from "../lib/routes/agent.js";
import learn from "../lib/routes/learn.js";
import mail from "../lib/routes/mail.js";
import { live, tool } from "../lib/routes/live.js";

export const config = { maxDuration: 60 };
const ROUTES = { vision, translate, models, grammar, agent, learn, mail, live, tool };

export default async function handler(req, res) {
  const u = new URL(req.url || "/", "http://x");
  const fn = req.query?.fn || u.searchParams.get("fn") || u.pathname.split("/").pop();
  const route = ROUTES[fn];
  if (!route) return send(res, 404, { error: "Unknown route" });
  return route(req, res);
}
