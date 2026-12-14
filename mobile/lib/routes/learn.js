// Self-learning: after a conversation, Ultron notes durable things about its owner — how he talks
// (language mix, his words), opinions, likes/dislikes, corrections — so later answers fit him better.
import { authorized, send, body, clip } from "../util.js";
import { generate, textOf } from "../gemini.js";
import { memList, memAdd, memDelete } from "../store.js";

const MAX = 80;
const SECRET = /\b(\d{4,}[- ]?\d{4,}|otp|upi pin|password|passcode|cvv|pin is)\b/i;

export default async function handler(req, res) {
  if (req.method !== "POST") return send(res, 405, { error: "POST only" });
  if (!authorized(req, res)) return;
  const { history = [] } = await body(req);
  const turns = history.slice(-16).map((h) => `${h.role === "user" ? "HIM" : "ULTRON"}: ${clip(h.text, 400)}`).join("\n");
  if (!/HIM:/.test(turns)) return send(res, 200, { added: [], removed: 0 });
  const rows = (await memList()).filter((r) => ["learned", "note", "rule"].includes(r.kind));
  const known = rows.map((r) => `[${r.id}] ${r.text}`).join("\n").slice(-5000);
  let out;
  try {
    const { content } = await generate({
      contents: [{ role: "user", parts: [{ text: `You maintain the long-term notes of a personal voice assistant about its owner.
Read this conversation and pick out at most 3 NEW durable things worth remembering about HIM (his own words only, not the assistant's):
- how he talks: languages he mixes (English/Hindi/Marathi...), favourite words or phrases, what his short words mean ("Aai" = his mother);
- his opinions, likes and dislikes, preferences about how answers should be;
- corrections he made ("no, I meant ..."), recurring people/places/routines.
Skip: one-off requests, small talk, anything already known, guesses, and never passwords, PINs, OTPs, card or account numbers, or health details.
If something he said contradicts a known note, list that note's id in "remove".
Known notes:
${known || "(none)"}

Conversation:
${turns}

Reply as JSON only: {"add": ["short third-person fact", ...], "remove": [ids]}` }] }],
      brain: "fast", config: { temperature: 0.1, maxOutputTokens: 400, responseMimeType: "application/json" },
    });
    out = JSON.parse(textOf(content).replace(/^```(json)?|```$/g, ""));
  } catch {
    return send(res, 200, { added: [], removed: 0 }); // busy: try again after the next conversation
  }
  const added = [];
  for (const f of (out.add || []).slice(0, 3)) {
    const t = clip(String(f).trim(), 200);
    if (!t || SECRET.test(t) || rows.some((r) => r.text.toLowerCase() === t.toLowerCase())) continue;
    await memAdd("learned", t, {}); added.push(t);
  }
  let removed = 0;
  const learnedIds = new Set(rows.filter((r) => r.kind === "learned").map((r) => r.id));
  for (const id of (out.remove || []).slice(0, 3)) if (learnedIds.has(Number(id))) { await memDelete(Number(id)); removed++; }
  // keep the newest MAX learned notes
  const learned = (await memList("learned"));
  for (const r of learned.slice(0, Math.max(0, learned.length - MAX))) await memDelete(r.id);
  send(res, 200, { added, removed });
}
