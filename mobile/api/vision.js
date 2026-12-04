// Camera vision: a photo from the phone + a question -> Gemini describes / reads / translates it.
import { authorized, send, body, clip } from "../lib/util.js";
import { generate } from "../lib/gemini.js";

export const config = { maxDuration: 60 };

export default async function handler(req, res) {
  if (req.method !== "POST") return send(res, 405, { error: "POST only" });
  if (!authorized(req, res)) return;
  const { image = "", question = "", lang = "english" } = await body(req);
  if (!image || image.length < 1000) return send(res, 400, { error: "No photo received." });
  try {
    const { content, model } = await generate({
      contents: [{ role: "user", parts: [
        { inlineData: { mimeType: "image/jpeg", data: image } },
        { text: `You are Ultron, looking through the user's phone camera. ${clip(question, 200) || "What is this?"}\nAnswer for speaking aloud in 1-4 short sentences (reply in ${lang}). Read important text exactly (amounts, dates, names). If it's a bill, give the total and due date. If it's a medicine, give the name and what the label says about dose. If text is in another language, translate it.` },
      ] }],
      config: { temperature: 0.2, maxOutputTokens: 400 },
    });
    send(res, 200, { reply: content.parts.map((p) => p.text || "").join("").trim(), model });
  } catch (e) {
    send(res, 200, { reply: clip(e.message, 200), error: true });
  }
}
