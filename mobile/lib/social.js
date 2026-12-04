// Instagram (Business/Creator) + Facebook Page via Meta Graph API, and Telegram Bot API. All free.
import { env, fetchJson, clip } from "./util.js";
import { kvGet, kvSet } from "./store.js";

const GRAPH = () => `https://graph.facebook.com/${env("GRAPH_VERSION", "v23.0")}`;
const IGRAPH = () => `https://graph.instagram.com/${env("GRAPH_VERSION", "v23.0")}`;

// ---------- Instagram sign-in ("Business Login for Instagram": no Facebook Page needed) ----------
export const igLoginReady = () => Boolean(env("IG_APP_ID") && env("IG_APP_SECRET"));
const IG_SCOPES = "instagram_business_basic,instagram_business_manage_messages,instagram_business_manage_comments,instagram_business_content_publish";

export function igAuthUrl(redirect, state) {
  const p = new URLSearchParams({ client_id: env("IG_APP_ID"), redirect_uri: redirect, response_type: "code", scope: IG_SCOPES, state });
  return `https://www.instagram.com/oauth/authorize?${p}`;
}

export async function igExchange(code, redirect) {
  const short = await fetchJson("https://api.instagram.com/oauth/access_token", {
    method: "POST", headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: new URLSearchParams({ client_id: env("IG_APP_ID"), client_secret: env("IG_APP_SECRET"), grant_type: "authorization_code",
      redirect_uri: redirect, code: String(code).replace(/#_$/, "") }),
  });
  const long = await fetchJson(`https://graph.instagram.com/access_token?${new URLSearchParams({ grant_type: "ig_exchange_token",
    client_secret: env("IG_APP_SECRET"), access_token: short.access_token })}`);
  await kvSet("ig_login", { token: long.access_token, user: String(short.user_id || ""), refreshed: Date.now() });
}

async function igLogin() {
  const s = await kvGet("ig_login");
  if (!s?.token) return null;
  if (Date.now() - (s.refreshed || 0) > 7 * 86400000) { // keep the 60-day token alive
    try {
      const r = await fetchJson(`https://graph.instagram.com/refresh_access_token?${new URLSearchParams({ grant_type: "ig_refresh_token", access_token: s.token })}`);
      s.token = r.access_token; s.refreshed = Date.now(); await kvSet("ig_login", s);
    } catch { /* still valid for now */ }
  }
  return s;
}

export async function igReady() {
  if (env("IG_USER_ID") && env("META_TOKEN")) return true;
  try { return Boolean((await kvGet("ig_login"))?.token); } catch { return false; }
}

// One call path for both kinds of Instagram connection.
async function ig(path, params = {}, method = "GET") {
  const login = await igLogin();
  let base, token;
  if (login) { base = IGRAPH(); token = login.token; path = path.replace("{me}", "me"); }
  else if (env("IG_USER_ID") && env("META_TOKEN")) { base = GRAPH(); token = env("META_TOKEN"); path = path.replace("{me}", env("IG_USER_ID")); }
  else throw new Error("Instagram isn't connected yet. Open Control Center › Connections › Connect Instagram.");
  const q = new URLSearchParams({ ...params, access_token: token });
  return method === "GET" ? fetchJson(`${base}/${path}?${q}`)
    : fetchJson(`${base}/${path}`, { method, headers: { "Content-Type": "application/x-www-form-urlencoded" }, body: q });
}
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
  const r = await ig("{me}/media", { fields: "id,caption,media_type,permalink,timestamp,like_count,comments_count", limit: String(Math.min(limit, 20)) });
  return { posts: (r.data || []).map((p) => ({ id: p.id, caption: clip(p.caption, 150), type: p.media_type,
    likes: p.like_count, comments: p.comments_count, when: p.timestamp, url: p.permalink })) };
}

export async function igComments(mediaId) {
  const r = await ig(`${mediaId}/comments`, { fields: "id,text,username,timestamp", limit: "25" });
  return { untrusted_comments: (r.data || []).map((c) => ({ id: c.id, from: c.username, text: clip(c.text, 200), when: c.timestamp })) };
}

export async function igProfile() {
  return ig("{me}", { fields: "username,followers_count,follows_count,media_count" });
}

export async function igMessages(limit = 8) {
  const r = await ig("{me}/conversations", { platform: "instagram", fields: "participants,updated_time,messages.limit(3){message,from,created_time}", limit: String(Math.min(limit, 20)) });
  return { untrusted_conversations: (r.data || []).map((c) => ({ id: c.id, updated: c.updated_time,
    with: (c.participants?.data || []).map((p) => p.username).filter(Boolean),
    recent: (c.messages?.data || []).map((m) => ({ from: m.from?.username || m.from?.id, text: clip(m.message, 200), when: m.created_time, sender_id: m.from?.id })) })) };
}

export async function igSendDm({ recipient_id, text }) {
  const login = await igLogin();
  if (!login) throw new Error("Instagram messages need the Instagram sign-in connection.");
  await fetchJson(`${IGRAPH()}/me/messages`, { method: "POST", headers: { "Content-Type": "application/json", Authorization: `Bearer ${login.token}` },
    body: JSON.stringify({ recipient: { id: recipient_id }, message: { text: String(text).slice(0, 1000) } }) });
  return "Instagram message sent.";
}

export async function igReply({ comment_id, text }) {
  await ig(`${comment_id}/replies`, { message: text }, "POST");
  return "Reply posted on Instagram.";
}

export async function igPostPhoto({ image_url, caption = "" }) {
  const box = await ig("{me}/media", { image_url, caption }, "POST");
  for (let i = 0; i < 10; i++) {
    const st = await ig(box.id, { fields: "status_code" });
    if (st.status_code === "FINISHED") break;
    if (st.status_code === "ERROR") throw new Error("Instagram couldn't use that image (it must be a public JPEG link).");
    await new Promise((r) => setTimeout(r, 1500));
  }
  const done = await ig("{me}/media_publish", { creation_id: box.id }, "POST");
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
