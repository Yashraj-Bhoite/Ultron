// The app's Memory screen: list, add a note or rule, delete an item. Owner only (app password).
import { authorized, send, body, clip } from "../lib/util.js";
import { memList, memAdd, memDelete, kvGet, kvSet } from "../lib/store.js";

export default async function handler(req, res) {
  if (!authorized(req, res)) return;
  try {
    if (req.method === "POST") {
      const { action, id, kind, text } = await body(req);
      if (action === "about") await kvSet("about_me", clip(String(text || ""), 4000));
      else if (action === "delete") await memDelete(Number(id));
      else if (action === "add" && String(text || "").trim())
        await memAdd(kind === "rule" ? "rule" : "note", clip(text, 400));
      else return send(res, 400, { error: "Unknown action" });
    }
    const rows = await memList();
    const about = String((await kvGet("about_me")) || "");
    send(res, 200, { about, items: rows.slice(-200).reverse().map((r) => ({ id: r.id, kind: r.kind, text: r.text,
      phone: r.data?.phone || "", source: r.source, at: r.created_at })) });
  } catch (e) {
    send(res, 500, { error: clip(e.message, 200) });
  }
}
