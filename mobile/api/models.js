// Diagnostics: which Gemini models Ultron would use for each brain, and how fast each answers.
import { authorized, send, env, fetchJson } from "../lib/util.js";
import { models } from "../lib/gemini.js";

export const config = { maxDuration: 60 };

export default async function handler(req, res) {
  if (!authorized(req, res)) return;
  const out = { auto: await models("auto"), fast: await models("fast"), smart: await models("smart"), timing: {} };
  const all = [...new Set([...out.fast, ...out.smart])];
  await Promise.all(all.map(async (m) => {
    const t = Date.now();
    try {
      await fetchJson(`https://generativelanguage.googleapis.com/v1beta/models/${m}:generateContent`, {
        method: "POST", headers: { "Content-Type": "application/json", "x-goog-api-key": env("GEMINI_API_KEY") },
        body: JSON.stringify({ contents: [{ role: "user", parts: [{ text: "Say OK." }] }], generationConfig: { maxOutputTokens: 20 } }),
      }, 20000);
      out.timing[m] = `${Date.now() - t} ms`;
    } catch (e) { out.timing[m] = `failed after ${Date.now() - t} ms: ${String(e.message).slice(0, 80)}`; }
  }));
  send(res, 200, out);
}
