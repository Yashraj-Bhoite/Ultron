// Google Gemini (free tier from AI Studio, no billing). Tries the next model if one is busy.
import { env, fetchJson } from "./util.js";

export const geminiReady = () => Boolean(env("GEMINI_API_KEY"));

// "brain" from the app's settings: auto (env order), fast, smart.
const BRAINS = { fast: ["gemini-3.1-flash-lite", "gemini-2.5-flash-lite"], smart: ["gemini-2.5-flash", "gemini-3.1-flash-lite"] };

function models(brain = "auto") {
  const list = [...(BRAINS[brain] || []), env("GEMINI_MODEL", "gemini-3.1-flash-lite"), ...env("GEMINI_FALLBACKS", "gemini-2.5-flash,gemini-2.5-flash-lite").split(",")];
  return [...new Set(list.map((m) => m.trim()).filter(Boolean))];
}

export async function generate({ contents, system = "", tools = [], brain = "auto" }) {
  if (!geminiReady()) throw new Error("GEMINI_API_KEY is missing in Vercel settings.");
  const body = {
    contents,
    ...(system ? { systemInstruction: { parts: [{ text: system }] } } : {}),
    ...(tools.length ? { tools: [{ functionDeclarations: tools }] } : {}),
    generationConfig: { temperature: 0.4, maxOutputTokens: 1024 },
  };
  let last;
  for (const model of models(brain)) {
    try {
      const r = await fetchJson(`https://generativelanguage.googleapis.com/v1beta/models/${model}:generateContent`, {
        method: "POST",
        headers: { "Content-Type": "application/json", "x-goog-api-key": env("GEMINI_API_KEY") },
        body: JSON.stringify(body),
      }, 25000);
      const content = r.candidates?.[0]?.content;
      if (!content?.parts?.length) throw Object.assign(new Error("Empty answer"), { status: 503 });
      return { content, model };
    } catch (e) {
      last = e;
      if (![404, 429, 500, 503].includes(e.status) && e.name !== "AbortError") throw e;
    }
  }
  throw new Error(last?.status === 429 ? "Gemini's free limit is used up for now. Try again in a minute." : `Gemini is not answering (${last?.message || "error"}).`);
}
