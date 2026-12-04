// Live translator: one spoken line -> the other language (natural, spoken style).
import { authorized, send, body, clip } from "../lib/util.js";
import { generate } from "../lib/gemini.js";

const NAMES = { en: "English", hi: "Hindi", mr: "Marathi", gu: "Gujarati", ta: "Tamil", te: "Telugu", kn: "Kannada", ml: "Malayalam",
  bn: "Bengali", ur: "Urdu", es: "Spanish", fr: "French", de: "German", ar: "Arabic", ja: "Japanese", zh: "Chinese" };

export default async function handler(req, res) {
  if (req.method !== "POST") return send(res, 405, { error: "POST only" });
  if (!authorized(req, res)) return;
  const { text = "", from = "hi", to = "en" } = await body(req);
  if (!String(text).trim()) return send(res, 400, { error: "Nothing to translate." });
  try {
    const { content } = await generate({
      contents: [{ role: "user", parts: [{ text: `You are a live interpreter between ${NAMES[from] || from} (code ${from}) and ${NAMES[to] || to} (code ${to}). The text below came from speech recognition and may be romanised or slightly wrong. Decide which of the two languages it is in and translate it into the OTHER one, in natural spoken style, keeping meaning and politeness. Write the translation in that language's own script.\nReply as JSON only: {"to":"<code of the output language>","text":"<translation>"}\n\nText: ${clip(text, 1000)}` }] }],
      brain: "fast", config: { temperature: 0.2, maxOutputTokens: 500, responseMimeType: "application/json" },
    });
    const raw = content.parts.map((p) => p.text || "").join("").trim();
    let out; try { out = JSON.parse(raw.replace(/^```(json)?|```$/g, "")); } catch { out = { to, text: raw }; }
    send(res, 200, { text: String(out.text || "").trim(), to: out.to === from ? from : to });
  } catch (e) {
    send(res, 200, { error: clip(e.message, 200) });
  }
}
