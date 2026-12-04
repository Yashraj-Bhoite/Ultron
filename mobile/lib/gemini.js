// Google Gemini (free tier from AI Studio, no billing).
// Ultron asks Google which models this key can use (Google retires models over time), picks the best
// for the chosen "brain", retries briefly when one is busy, and skips models that were switched off.
import { env, fetchJson } from "./util.js";

export const geminiReady = () => Boolean(env("GEMINI_API_KEY"));
const BASE = "https://generativelanguage.googleapis.com/v1beta";
const key = () => ({ "x-goog-api-key": env("GEMINI_API_KEY") });

let catalog = { at: 0, names: [] };
const retired = new Map(); // model -> time it may be tried again

async function available() {
  if (catalog.names.length && Date.now() - catalog.at < 6 * 3600000) return catalog.names;
  try {
    const r = await fetchJson(`${BASE}/models?pageSize=200`, { headers: key() }, 8000);
    const names = (r.models || [])
      .filter((m) => (m.supportedGenerationMethods || []).includes("generateContent"))
      .map((m) => m.name.replace(/^models\//, ""))
      .filter((n) => /^gemini-/.test(n) && /flash|pro/.test(n) &&
        !/tts|image|audio|embed|live|vision|exp|learnlm|robotics|computer|native|thinking|nano|banana/.test(n));
    if (names.length) catalog = { at: Date.now(), names };
  } catch { /* keep the last list */ }
  return catalog.names;
}

const version = (n) => (/latest/.test(n) ? 0.5 : parseFloat((n.match(/gemini-(\d+(?:\.\d+)?)/) || [])[1] || 0));
const newestFirst = (list) => [...list].sort((a, b) => version(b) - version(a) || Number(/preview/.test(a)) - Number(/preview/.test(b)));

export async function models(brain = "auto") {
  const names = await available();
  const lite = newestFirst(names.filter((n) => /flash-lite/.test(n)));
  const flash = newestFirst(names.filter((n) => /flash/.test(n) && !/lite/.test(n)));
  const pro = newestFirst(names.filter((n) => /pro/.test(n)));
  // Best first, then every other free model as a reserve: each model has its own free quota,
  // so when the newest ones are busy an older one usually still answers.
  let order = brain === "smart"
    ? [...flash.slice(0, 2), ...lite.slice(0, 2), ...pro.slice(0, 1), ...flash.slice(2), ...lite.slice(2)]
    : [...lite.slice(0, 2), ...flash.slice(0, 2), ...lite.slice(2), ...flash.slice(2)];
  const pinned = env("GEMINI_MODEL");
  if (pinned) order.unshift(pinned);
  if (!names.length) order = [...order, "gemini-3.1-flash-lite", "gemini-flash-lite-latest", "gemini-flash-latest"];
  const now = Date.now();
  return [...new Set(order)].filter((m) => !(retired.get(m) > now)).slice(0, 8);
}

const slow = new Map(); // model -> time it counts as healthy again (busy / timed out recently)

async function callModel(model, body, signal) {
  const r = await fetch(`${BASE}/models/${model}:generateContent`, {
    method: "POST", headers: { "Content-Type": "application/json", ...key() }, body,
    signal: AbortSignal.any([signal, AbortSignal.timeout(15000)]),
  });
  const text = await r.text();
  let data; try { data = JSON.parse(text); } catch { data = {}; }
  if (!r.ok) throw Object.assign(new Error(`${r.status} ${data?.error?.message || r.statusText}`.slice(0, 200)), { status: r.status });
  const content = data.candidates?.[0]?.content;
  if (!content?.parts?.length) throw Object.assign(new Error("Empty answer"), { status: 503 });
  return content;
}

/**
 * Ask the best model; if it hasn't answered in 3.5 s, also ask the next one and use whichever
 * answers first (Gemini's free servers are sometimes overloaded). Busy models are avoided for 5 min.
 */
export async function generate({ contents, system = "", tools = [], brain = "auto", config = {}, rawTools = null }) {
  if (!geminiReady()) throw new Error("GEMINI_API_KEY is missing in Vercel settings.");
  const body = JSON.stringify({
    contents,
    ...(system ? { systemInstruction: { parts: [{ text: system }] } } : {}),
    ...(rawTools ? { tools: rawTools } : tools.length ? { tools: [{ functionDeclarations: tools }] } : {}),
    generationConfig: { temperature: 0.4, maxOutputTokens: 1024, ...config },
  });
  const now = Date.now();
  const list = (await models(brain)).map((m, i) => [m, i]).sort(([a, i], [b, j]) =>
    Number((slow.get(a) || 0) > now) - Number((slow.get(b) || 0) > now) || i - j).map(([m]) => m);
  return new Promise((resolve, reject) => {
    let next = 0, pending = 0, done = false, busy = false, daily = false, last = null;
    const started = Date.now();
    const ctrls = [];
    const finish = (err, value) => {
      if (done) return; done = true; ctrls.forEach((c) => c.abort());
      if (err) reject(err); else resolve(value);
    };
    let round = 0; const again = [];
    const giveUp = () => {
      // Busy moments usually pass in a second or two: one quiet retry with the models that were only busy.
      if (busy && again.length && round === 0 && Date.now() - started < 20000) {
        round = 1; list.splice(0, list.length, ...again.slice(0, 3)); next = 0;
        return void setTimeout(launch, 1500);
      }
      catalog.at = 0; // re-check the model list next time
      finish(new Error(busy ? (daily ? "Today's free Gemini limit is used up for the fast models. I'll be back to full speed after the daily reset (around 1:30 PM)."
        : "Gemini's free servers are very busy right now. Give me a minute and ask again.")
        : `Gemini isn't answering (${String(last?.message || "error").slice(0, 120)}).`));
    };
    const launch = () => {
      if (done) return;
      if (next >= list.length) { if (pending === 0) giveUp(); return; }
      const model = list[next++];
      const ctrl = new AbortController(); ctrls.push(ctrl); pending++;
      const hedge = setTimeout(launch, 3500);
      callModel(model, body, ctrl.signal).then((content) => {
        clearTimeout(hedge); pending--; slow.delete(model);
        finish(null, { content, model });
      }).catch((e) => {
        clearTimeout(hedge); pending--;
        if (done) return;
        last = e;
        if (e.status === 404 || /no longer available|not found|deprecated/i.test(e.message)) retired.set(model, Date.now() + 7 * 86400000);
        else if (e.status === 429 && /per ?day|PerDay|daily/i.test(e.message)) { busy = true; daily = true; slow.set(model, Date.now() + 3 * 3600000); }
        else if (e.status === 429 || e.status >= 500 || e.name === "AbortError" || e.name === "TimeoutError") {
          busy = true; slow.set(model, Date.now() + (e.status === 429 ? 60000 : 120000)); // per-minute limits reset quickly
          if (!again.includes(model)) again.push(model);
        }
        else return finish(e); // a real request problem: don't hide it
        launch();
      });
    };
    launch();
  });
}

/** Live answer from Google Search (news, scores, weather, prices...). */
export async function searchAnswer(query) {
  const { content } = await generate({
    contents: [{ role: "user", parts: [{ text: `Answer from a live Google search, briefly (2-4 sentences, spoken style, include key numbers and dates). Question: ${query}` }] }],
    rawTools: [{ googleSearch: {} }],
  });
  return textOf(content);
}

/** The spoken text of a reply: skips "thought" parts and drops a sentence the model repeated. */
export function textOf(content) {
  const parts = (content?.parts || []).filter((p) => p.text && !p.thought).map((p) => p.text.trim()).filter(Boolean);
  const uniq = parts.filter((t, i) => parts.indexOf(t) === i);
  const seen = new Set(); const out = [];
  for (const sent of uniq.join(" ").split(/(?<=[.!?।])\s+/)) {
    const k = sent.toLowerCase().replace(/[^\p{L}\p{N}]/gu, "");
    if (k.length > 12 && seen.has(k)) continue;
    seen.add(k); out.push(sent);
  }
  return out.join(" ").trim();
}
