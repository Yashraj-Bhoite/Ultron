// "What's this song?": a 10-second phone recording -> Gemini names the song (or the lyrics it hears)
// -> the matching YouTube video, so Ultron can say the name and play it.
import { authorized, send, body, clip } from "../lib/util.js";
import { generate } from "../lib/gemini.js";
import * as G from "../lib/google.js";

export const config = { maxDuration: 60 };

const PROMPT = `You are a music recognition expert. This is a short phone recording of music playing nearby, possibly in a noisy crowded place, or someone singing or humming.
Identify the song. Reply with JSON only:
{"title": "", "artist": "", "language": "", "confidence": 0.0, "lyrics_heard": ""}
- confidence 0..1 for title+artist being exactly right.
- lyrics_heard: the clearest lyric line you heard, in its original language written in Latin letters.
- If there is no music or singing, leave title empty and confidence 0.`;

export default async function handler(req, res) {
  if (req.method !== "POST") return send(res, 405, { error: "POST only" });
  if (!authorized(req, res)) return;
  const { audio = "", mime = "audio/wav" } = await body(req);
  if (!audio || audio.length < 2000) return send(res, 400, { error: "No recording received." });
  let guess = {};
  try {
    const { content, model } = await generate({
      contents: [{ role: "user", parts: [{ inlineData: { mimeType: mime, data: audio } }, { text: PROMPT }] }],
      config: { responseMimeType: "application/json", temperature: 0.1, maxOutputTokens: 300 },
    });
    guess = JSON.parse(content.parts.map((p) => p.text || "").join("").replace(/^```json|```$/g, "").trim() || "{}");
    guess.model = model;
  } catch (e) {
    return send(res, 200, { found: false, error: clip(e.message, 200) });
  }
  const title = clip(guess.title, 120), artist = clip(guess.artist, 120), lyrics = clip(guess.lyrics_heard, 200);
  const conf = Number(guess.confidence) || 0;
  const query = title && conf >= 0.45 ? `${title} ${artist}`.trim() : lyrics ? `${lyrics} song` : "";
  let video = null;
  if (query) {
    try { video = (await G.youtubeSearch(query, 1)).videos[0] || null; } catch { video = null; } // Google not connected: name only
  }
  const found = Boolean((title && conf >= 0.45) || video);
  send(res, 200, { found, title, artist, language: clip(guess.language, 40), confidence: conf, lyrics, video, model: guess.model });
}
