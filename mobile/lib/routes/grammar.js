// Grammar helper: the phone sends a sentence you typed in English; returns the corrected version (or "no change").
import { authorized, send, body, clip } from "../util.js";
import { generate, textOf } from "../gemini.js";

export default async function handler(req, res) {
  if (req.method !== "POST") return send(res, 405, { error: "POST only" });
  if (!authorized(req, res)) return;
  const { text = "" } = await body(req);
  const t = clip(String(text).trim(), 1200);
  if (t.length < 8) return send(res, 200, { changed: false });
  try {
    const { content } = await generate({
      contents: [{ role: "user", parts: [{ text: `Correct the grammar, spelling, punctuation and capitalisation of this English text someone is typing on their phone. Keep their meaning, tone, names, emojis and line breaks; don't make it more formal or longer. If it's already fine, or it isn't English (e.g. Hinglish or Hindi), set changed to false.
Reply as JSON only: {"changed": true|false, "fixed": "<corrected text>"}

Text: ${t}` }] }],
      brain: "fast", config: { temperature: 0, maxOutputTokens: 600, responseMimeType: "application/json" },
    });
    let out; try { out = JSON.parse(textOf(content).replace(/^```(json)?|```$/g, "")); } catch { out = { changed: false }; }
    const fixed = String(out.fixed || "").trim();
    const same = fixed.replace(/\s+/g, " ").toLowerCase() === t.replace(/\s+/g, " ").toLowerCase() && fixed === t;
    send(res, 200, { changed: Boolean(out.changed) && Boolean(fixed) && !same, fixed });
  } catch {
    send(res, 200, { changed: false }); // quietly skip when Gemini is busy
  }
}
