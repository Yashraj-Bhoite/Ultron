// Instagram (Business/Creator) + Facebook Page via Meta Graph API, and Telegram Bot API. All free.
import { env, fetchJson, clip } from "./util.js";

const GRAPH = () => `https://graph.facebook.com/${env("GRAPH_VERSION", "v23.0")}`;
export const igReady = () => Boolean(env("IG_USER_ID") && env("META_TOKEN"));
export const fbReady = () => Boolean(env("FB_PAGE_ID") && env("FB_PAGE_TOKEN"));
export const tgReady = () => Boolean(env("TELEGRAM_BOT_TOKEN") && env("TELEGRAM_CHAT_ID"));

function need(ok, what) {
  if (!ok) throw new Error(`${what} isn't connected yet. See MOBILE_SETUP.md, step for ${what}.`);
}

async function graph(path, params = {}, method = "GET", token = env("META_TOKEN")) {
  const q = new URLSearchParams({ ...params, access_token: token });
  return method === "GET"
    ? fetchJson(`${GRAPH()}/${path}?${q}`)
    : fetchJson(`${GRAPH()}/${path}`, { method, headers: { "Content-Type": "application/x-www-form-urlencoded" }, body: q });
}

// ---------- Instagram ----------
export async function igRecent(limit = 6) {
  need(igReady(), "Instagram");
  const r = await graph(`${env("IG_USER_ID")}/media`, {
    fields: "id,caption,media_type,permalink,timestamp,like_count,comments_count", limit: String(Math.min(limit, 20)) });
  return { posts: (r.data || []).map((p) => ({ id: p.id, caption: clip(p.caption, 150), type: p.media_type,
    likes: p.like_count, comments: p.comments_count, when: p.timestamp, url: p.permalink })) };
}

export async function igComments(mediaId) {
  need(igReady(), "Instagram");
  const r = await graph(`${mediaId}/comments`, { fields: "id,text,username,timestamp", limit: "25" });
  return { comments: (r.data || []).map((c) => ({ id: c.id, from: c.username, text: clip(c.text, 200), when: c.timestamp })) };
}

export async function igProfile() {
  need(igReady(), "Instagram");
  return graph(env("IG_USER_ID"), { fields: "username,followers_count,follows_count,media_count" });
}

export async function igReply({ comment_id, text }) {
  need(igReady(), "Instagram");
  await graph(`${comment_id}/replies`, { message: text }, "POST");
  return "Reply posted on Instagram.";
}

export async function igPostPhoto({ image_url, caption = "" }) {
  need(igReady(), "Instagram");
  const box = await graph(`${env("IG_USER_ID")}/media`, { image_url, caption }, "POST");
  for (let i = 0; i < 10; i++) { // wait until Instagram has fetched the image
    const st = await graph(box.id, { fields: "status_code" });
    if (st.status_code === "FINISHED") break;
    if (st.status_code === "ERROR") throw new Error("Instagram couldn't use that image (it must be a public JPEG link).");
    await new Promise((r) => setTimeout(r, 1500));
  }
  const done = await graph(`${env("IG_USER_ID")}/media_publish`, { creation_id: box.id }, "POST");
  return `Posted on Instagram (id ${done.id}).`;
}

// ---------- Facebook Page ----------
export async function fbRecent(limit = 5) {
  need(fbReady(), "Facebook Page");
  const r = await graph(`${env("FB_PAGE_ID")}/posts`, { fields: "id,message,created_time,permalink_url", limit: String(Math.min(limit, 20)) }, "GET", env("FB_PAGE_TOKEN"));
  return { posts: (r.data || []).map((p) => ({ id: p.id, text: clip(p.message, 150), when: p.created_time, url: p.permalink_url })) };
}

export async function fbPost({ message, link = "" }) {
  need(fbReady(), "Facebook Page");
  const r = await graph(`${env("FB_PAGE_ID")}/feed`, link ? { message, link } : { message }, "POST", env("FB_PAGE_TOKEN"));
  return `Posted on your Facebook Page (id ${r.id}).`;
}

// ---------- Telegram ----------
export async function tgSend(text, chatId = env("TELEGRAM_CHAT_ID")) {
  need(Boolean(env("TELEGRAM_BOT_TOKEN") && chatId), "Telegram");
  await fetchJson(`https://api.telegram.org/bot${env("TELEGRAM_BOT_TOKEN")}/sendMessage`, {
    method: "POST", headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ chat_id: chatId, text: String(text).slice(0, 4000) }),
  });
  return "Sent to your Telegram.";
}
