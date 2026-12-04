// Telegram webhook: chat with Ultron from Telegram too. Only the owner's chat is answered.
import { env, send, body, clip } from "../lib/util.js";
import { chat, confirmAction } from "../lib/brain.js";
import { tgSend } from "../lib/social.js";
import { kvGet, kvSet, kvDel } from "../lib/store.js";

export const config = { maxDuration: 60 };

export default async function handler(req, res) {
  const secret = env("TELEGRAM_WEBHOOK_SECRET");
  if (!secret || req.headers["x-telegram-bot-api-secret-token"] !== secret) return send(res, 401, { error: "no" });
  const update = await body(req);
  const msg = update.message;
  const chatId = String(msg?.chat?.id || "");
  if (!msg?.text || chatId !== env("TELEGRAM_CHAT_ID")) return send(res, 200, { ok: true });
  const text = msg.text.trim();
  try {
    const waiting = await kvGet("tg_pending");
    if (waiting && /^(yes|y|haan|ha|confirm|ok|do it|send( it)?|post( it)?)\b/i.test(text)) {
      await kvDel("tg_pending");
      await tgSend(await confirmAction(waiting, true), chatId);
    } else {
      if (waiting) { await kvDel("tg_pending"); await confirmAction(waiting, false); }
      const history = (await kvGet("tg_history")) || [];
      const out = await chat(text, history);
      await kvSet("tg_history", [...history, { role: "user", text }, { role: "model", text: out.reply }].slice(-12));
      let reply = out.reply;
      if (out.confirm) {
        await kvSet("tg_pending", out.confirm.id);
        reply += `\n\n${out.confirm.summary}\n\nReply YES to confirm.`;
      }
      for (const a of out.actions) reply += `\n${a.open}`;
      await tgSend(reply, chatId);
    }
  } catch (e) {
    await tgSend(`Error: ${clip(e.message, 200)}`, chatId).catch(() => {});
  }
  send(res, 200, { ok: true });
}
