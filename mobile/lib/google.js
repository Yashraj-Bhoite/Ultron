// Google sign-in (one-time) + Gmail, Calendar and YouTube calls. All free API quotas.
import crypto from "node:crypto";
import { env, fetchJson, clip } from "./util.js";
import { kvGet, kvSet, kvDel } from "./store.js";

export const SCOPES = [
  "openid",
  "email",
  "https://www.googleapis.com/auth/gmail.modify", // read, label, archive, trash, send (no permanent delete)
  "https://www.googleapis.com/auth/calendar.events",
  "https://www.googleapis.com/auth/youtube.readonly",
];

export const googleReady = () => Boolean(env("GOOGLE_CLIENT_ID") && env("GOOGLE_CLIENT_SECRET"));

export function authUrl(redirect, state) {
  const p = new URLSearchParams({
    client_id: env("GOOGLE_CLIENT_ID"),
    redirect_uri: redirect,
    response_type: "code",
    scope: SCOPES.join(" "),
    access_type: "offline",
    prompt: "consent select_account", // so a second account can be picked
    state,
  });
  return `https://accounts.google.com/o/oauth2/v2/auth?${p}`;
}

export async function exchangeCode(code, redirect) {
  const tok = await fetchJson("https://oauth2.googleapis.com/token", {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: new URLSearchParams({
      code, redirect_uri: redirect, grant_type: "authorization_code",
      client_id: env("GOOGLE_CLIENT_ID"), client_secret: env("GOOGLE_CLIENT_SECRET"),
    }),
  });
  if (!tok.refresh_token) throw new Error("Google didn't return a refresh token. Remove Ultron's access at myaccount.google.com/permissions and connect again.");
  await saveAccount(emailOf(tok.id_token), tok);
}

// ---------- accounts ----------
// The main account (Gmail, Calendar, YouTube) stays under "google_refresh"; more Gmail accounts are in "google_more".
const cache = new Map(); // email ("" = main) -> { token, exp }
const MAIN = "";
const low = (s) => String(s || "").trim().toLowerCase();

// The token comes straight from Google over HTTPS, so its contents can be read without checking the signature.
function emailOf(idToken) {
  try { return low(JSON.parse(Buffer.from(String(idToken).split(".")[1], "base64url").toString()).email); } catch { return ""; }
}
const remember = (key, tok) => cache.set(key, { token: tok.access_token, exp: Date.now() + (tok.expires_in - 60) * 1000 });

async function mainEmail() {
  let e = low(await kvGet("google_email"));
  if (!e && (await kvGet("google_refresh"))) { // connected before Ultron could hold several accounts
    e = low((await g(`${GM}/profile`)).emailAddress);
    if (e) await kvSet("google_email", e);
  }
  return e;
}

async function saveAccount(email, tok) {
  let main = ""; try { main = await mainEmail(); } catch { /* expired or offline: decided below */ }
  const more = (await kvGet("google_more")) || [], hasMain = Boolean(await kvGet("google_refresh"));
  const extra = email && email !== main && (hasMain || more.some((x) => x.email === email));
  if (extra) {
    await kvSet("google_more", [...more.filter((x) => x.email !== email), { email, refresh: tok.refresh_token }]);
    return remember(email, tok);
  }
  await kvSet("google_refresh", tok.refresh_token);
  if (email) await kvSet("google_email", email);
  remember(MAIN, tok);
}

/** Every connected account: key "" is the main one. tag marks which account an email id belongs to. */
export async function accounts() {
  const list = [];
  if (await kvGet("google_refresh")) list.push({ key: MAIN, tag: "", email: await mainEmail().catch(() => "") });
  for (const x of (await kvGet("google_more")) || [])
    if (x.refresh) list.push({ key: x.email, tag: crypto.createHash("sha256").update(x.email).digest("hex").slice(0, 6), email: x.email });
  return list;
}

/** For the settings screen: no tokens, and accounts that need signing in again are included. */
export async function accountList() {
  const main = await kvGet("google_refresh"), email = main ? await mainEmail().catch(() => "") : low(await kvGet("google_email"));
  return [...(main || email ? [{ email: email || "Main account", main: true, ok: Boolean(main) }] : []),
    ...((await kvGet("google_more")) || []).map((x) => ({ email: x.email, main: false, ok: Boolean(x.refresh) }))];
}

/** Only extra accounts can be removed here; Calendar and YouTube depend on the main one. */
export async function removeAccount(email) {
  const more = (await kvGet("google_more")) || [];
  if (!more.some((x) => x.email === low(email))) throw new Error("That account isn't one of the added accounts.");
  await kvSet("google_more", more.filter((x) => x.email !== low(email)));
  cache.delete(low(email));
}

async function pickAccount(name) {
  const all = await accounts();
  if (!name) return all[0]?.key ?? MAIN;
  const hit = all.filter((a) => a.email.includes(low(name)));
  if (hit.length !== 1) throw new Error(`Which account? Connected: ${all.map((a) => a.email).join(", ") || "none"}.`);
  return hit[0].key;
}

/** "ab12cd.18f0..." -> that account and Gmail's own id; ids without a tag belong to the main account. */
async function locate(id) {
  const [, tag, raw] = /^(?:([0-9a-f]{6})\.)?(.+)$/.exec(String(id || "")) || [];
  if (!tag) return { key: MAIN, raw: raw || "" };
  const a = (await accounts()).find((x) => x.tag === tag);
  if (!a) throw new Error("That email's account isn't connected any more.");
  return { key: a.key, raw, account: a.email };
}

async function byAccount(ids) {
  const groups = new Map();
  for (const id of ids) { const l = await locate(id); groups.set(l.key, [...(groups.get(l.key) || []), l.raw]); }
  return groups;
}

export async function connected() {
  if (!(await kvGet("google_refresh"))) return false;
  try { await token(); return true; } catch (e) { return !/expired/i.test(e.message); } // network hiccup ≠ disconnected
}

async function token(key = MAIN) {
  const hit = cache.get(key);
  if (hit && hit.exp > Date.now()) return hit.token;
  const more = key === MAIN ? null : (await kvGet("google_more")) || [];
  const refresh = key === MAIN ? await kvGet("google_refresh") : more.find((x) => x.email === key)?.refresh;
  if (!refresh) throw new Error("Google isn't connected yet. Open Settings in the app and tap Connect Google.");
  let tok;
  try { tok = await fetchJson("https://oauth2.googleapis.com/token", {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: new URLSearchParams({
      refresh_token: refresh, grant_type: "refresh_token",
      client_id: env("GOOGLE_CLIENT_ID"), client_secret: env("GOOGLE_CLIENT_SECRET"),
    }),
  }); } catch (e) {
    if (/invalid_grant|expired|revoked/i.test(e.message)) {
      if (key === MAIN) await kvDel("google_refresh"); // so the app shows "Connect Google" again
      else await kvSet("google_more", more.map((x) => (x.email === key ? { ...x, refresh: "" } : x)));
      throw new Error(`Your Google sign-in expired${key ? ` for ${key}` : ""}. Open Ultron settings › Connections and tap Connect Google — it takes 10 seconds.`);
    }
    throw e;
  }
  remember(key, tok);
  return tok.access_token;
}

async function g(url, opts = {}, key = MAIN) {
  const t = await token(key);
  return fetchJson(url, { ...opts, headers: { Authorization: `Bearer ${t}`, "Content-Type": "application/json", ...(opts.headers || {}) } });
}

// ---------- Gmail ----------
const GM = "https://gmail.googleapis.com/gmail/v1/users/me";
const hdr = (m, name) => (m.payload?.headers || []).find((h) => h.name.toLowerCase() === name.toLowerCase())?.value || "";
const b64 = (s) => Buffer.from(String(s || "").replace(/-/g, "+").replace(/_/g, "/"), "base64").toString("utf8");

export const address = (from) => low((/<([^>]+)>/.exec(from || "") || [, from])[1]);

/** Searches every connected account (or just one) and returns the newest first. */
export async function gmailSearch(query = "in:inbox", max = 8, account = "") {
  const all = await accounts(), only = account ? await pickAccount(account) : null;
  const use = account ? all.filter((a) => a.key === only) : all;
  if (!use.length) await token(); // explains how to connect
  const each = Math.min(20, use.length > 1 ? Math.max(4, Math.ceil(max / use.length)) : max);
  const got = await Promise.allSettled(use.map((a) => searchOne(a, query, each)));
  if (got.every((x) => x.status === "rejected")) throw got[0].reason;
  const emails = got.flatMap((x) => x.value || []).sort((x, y) => y.at - x.at)
    .map(({ at, account: from, ...e }) => (all.length > 1 ? { ...e, account: from } : e));
  const problems = got.map((x, i) => (x.reason ? `${use[i].email || "main account"}: ${clip(x.reason.message, 140)}` : "")).filter(Boolean);
  return { query, count: emails.length, emails, ...(problems.length ? { problems } : {}) };
}

async function searchOne(a, query, max) {
  const list = await g(`${GM}/messages?${new URLSearchParams({ q: query, maxResults: String(max) })}`, {}, a.key);
  return Promise.all((list.messages || []).map(async ({ id }) => {
    const m = await g(`${GM}/messages/${id}?format=metadata&metadataHeaders=From&metadataHeaders=Subject&metadataHeaders=Date`, {}, a.key);
    return { id: a.tag ? `${a.tag}.${id}` : id, from: hdr(m, "From"), subject: hdr(m, "Subject"), date: hdr(m, "Date"),
      unread: (m.labelIds || []).includes("UNREAD"), snippet: clip(m.snippet, 160), at: Number(m.internalDate) || 0, account: a.email };
  }));
}

function bodyText(part) {
  if (!part) return "";
  if (part.mimeType === "text/plain" && part.body?.data) return b64(part.body.data);
  for (const p of part.parts || []) {
    const t = bodyText(p);
    if (t) return t;
  }
  if (part.mimeType === "text/html" && part.body?.data) return b64(part.body.data).replace(/<[^>]+>/g, " ");
  return "";
}

export async function gmailRead(id) {
  const l = await locate(id);
  const m = await g(`${GM}/messages/${encodeURIComponent(l.raw)}?format=full`, {}, l.key);
  return { id, from: hdr(m, "From"), to: hdr(m, "To"), subject: hdr(m, "Subject"), date: hdr(m, "Date"),
    body: clip(bodyText(m.payload) || m.snippet, 4000) };
}

async function labelId(name, key) {
  const { labels = [] } = await g(`${GM}/labels`, {}, key);
  const found = labels.find((l) => l.name.toLowerCase() === name.toLowerCase());
  if (found) return found.id;
  const made = await g(`${GM}/labels`, { method: "POST", body: JSON.stringify({ name, labelListVisibility: "labelShow", messageListVisibility: "show" }) }, key);
  return made.id;
}

export async function gmailOrganize({ ids = [], label = "", archive = false, mark_read = false }) {
  ids = ids.slice(0, 100);
  if (!ids.length) return "No emails given.";
  const remove = [...(archive ? ["INBOX"] : []), ...(mark_read ? ["UNREAD"] : [])];
  for (const [key, raw] of await byAccount(ids)) {
    const add = label ? [await labelId(label, key)] : [];
    await g(`${GM}/messages/batchModify`, { method: "POST", body: JSON.stringify({ ids: raw, addLabelIds: add, removeLabelIds: remove }) }, key);
  }
  return `Done for ${ids.length} email(s)${label ? `, labelled ${label}` : ""}${archive ? ", archived" : ""}${mark_read ? ", marked read" : ""}.`;
}

export async function gmailTrash(ids) {
  for (const [key, raw] of await byAccount(ids.slice(0, 100)))
    for (const id of raw) await g(`${GM}/messages/${encodeURIComponent(id)}/trash`, { method: "POST" }, key);
  return `Moved ${Math.min(ids.length, 100)} email(s) to Trash (recoverable for 30 days).`;
}

/** One plain-text email. Line breaks are removed from headers, so nobody else's text can add a hidden recipient. */
function rawMail({ to, subject, body, extra = [] }) {
  const line = (s) => String(s || "").replace(/[\r\n]+/g, " ").trim();
  const enc = (s) => `=?UTF-8?B?${Buffer.from(line(s)).toString("base64")}?=`;
  return Buffer.from([`To: ${line(to)}`, `Subject: ${enc(subject)}`, ...extra.map(line), "MIME-Version: 1.0",
    "Content-Type: text/plain; charset=UTF-8", "", body || ""].join("\r\n")).toString("base64url");
}

export async function gmailSend({ to, subject, body, account = "" }) {
  await g(`${GM}/messages/send`, { method: "POST", body: JSON.stringify({ raw: rawMail({ to, subject, body }) }) }, await pickAccount(account));
  return `Email sent to ${to}.`;
}

/** Everything needed to answer an email in its own thread. */
export async function gmailForReply(id) {
  const l = await locate(id);
  const m = await g(`${GM}/messages/${encodeURIComponent(l.raw)}?format=full`, {}, l.key);
  const t = await g(`${GM}/threads/${encodeURIComponent(m.threadId)}?format=minimal`, {}, l.key);
  const after = (t.messages || []).slice((t.messages || []).findIndex((x) => x.id === l.raw) + 1);
  return { key: l.key, account: l.account || (await mainEmail().catch(() => "")), threadId: m.threadId,
    from: hdr(m, "From"), to: hdr(m, "Reply-To") || hdr(m, "From"), subject: hdr(m, "Subject"), messageId: hdr(m, "Message-ID"), references: hdr(m, "References"),
    body: bodyText(m.payload) || m.snippet || "",
    bulk: Boolean(hdr(m, "List-Unsubscribe") || hdr(m, "List-Id") || /bulk|list|junk/i.test(hdr(m, "Precedence")) || /^auto-/i.test(hdr(m, "Auto-Submitted"))),
    answered: after.some((x) => (x.labelIds || []).some((y) => y === "SENT" || y === "DRAFT")) };
}

/** Saves a reply in Gmail › Drafts, in the same thread and account. Nothing is sent. */
export async function gmailReplyDraft(id, body, known = null) {
  const m = known || (await gmailForReply(id));
  const subject = /^re:/i.test(m.subject) ? m.subject : `Re: ${m.subject}`;
  const extra = m.messageId ? [`In-Reply-To: ${m.messageId}`, `References: ${`${m.references} ${m.messageId}`.trim()}`] : [];
  await g(`${GM}/drafts`, { method: "POST", body: JSON.stringify({ message: { threadId: m.threadId, raw: rawMail({ to: m.to, subject, body, extra }) } }) }, m.key);
  return `Draft reply to ${m.to} is in Gmail › Drafts${m.account ? ` (${m.account})` : ""}. Not sent.`;
}

export async function gmailDraft({ reply_to_id = "", to = "", subject = "", body = "", account = "" }) {
  if (reply_to_id) return gmailReplyDraft(reply_to_id, body);
  await g(`${GM}/drafts`, { method: "POST", body: JSON.stringify({ message: { raw: rawMail({ to, subject, body }) } }) }, await pickAccount(account));
  return `Draft${to ? ` to ${to}` : ""} is in Gmail › Drafts. Not sent.`;
}

// ---------- Calendar ----------
const CAL = "https://www.googleapis.com/calendar/v3/calendars/primary/events";
const TZ = () => env("TIMEZONE", "Asia/Kolkata");

export async function calendarList(days = 1) {
  const now = new Date();
  const end = new Date(now.getTime() + Math.min(Math.max(days, 1), 31) * 86400000);
  const r = await g(`${CAL}?${new URLSearchParams({ timeMin: now.toISOString(), timeMax: end.toISOString(), singleEvents: "true", orderBy: "startTime", maxResults: "25", timeZone: TZ() })}`);
  return { events: (r.items || []).map((e) => ({ title: e.summary || "(no title)", start: e.start?.dateTime || e.start?.date,
    end: e.end?.dateTime || e.end?.date, where: e.location || "", meet: e.hangoutLink || "" })) };
}

// Times without an offset ("2026-12-05T15:00") are the owner's local time zone.
export function eventTimes(start, end) {
  const hasZone = (s) => /([zZ]|[+-]\d\d:?\d\d)$/.test(String(s || ""));
  const s = String(start || "").trim();
  if (Number.isNaN(new Date(s).getTime())) throw new Error("I need a clear start time.");
  const one = (v) => (hasZone(v) ? { dateTime: new Date(v).toISOString() } : { dateTime: v.slice(0, 19).padEnd(19, ":00").slice(0, 19), timeZone: TZ() });
  let e = String(end || "").trim();
  if (!e || Number.isNaN(new Date(e).getTime())) {
    if (hasZone(s)) e = new Date(new Date(s).getTime() + 30 * 60000).toISOString();
    else e = new Date(new Date(`${s.slice(0, 19)}Z`).getTime() + 30 * 60000).toISOString().slice(0, 19);
  }
  return { start: one(s), end: one(e) };
}

export async function calendarAdd({ title, start, end, description = "" }) {
  const ev = await g(CAL, { method: "POST", body: JSON.stringify({ summary: title, description, ...eventTimes(start, end) }) });
  return { added: ev.summary, start: ev.start?.dateTime, link: ev.htmlLink };
}

// ---------- YouTube ----------
const YT = "https://www.googleapis.com/youtube/v3";
const vid = (id, s) => ({ title: s?.title, channel: s?.channelTitle || s?.videoOwnerChannelTitle, url: `https://www.youtube.com/watch?v=${id}` });

export async function youtubeSearch(query, max = 5) {
  const r = await g(`${YT}/search?${new URLSearchParams({ part: "snippet", type: "video", q: query, maxResults: String(Math.min(max, 10)) })}`);
  return { videos: (r.items || []).map((i) => vid(i.id.videoId, i.snippet)) };
}

export async function youtubeLiked(max = 10) {
  const r = await g(`${YT}/videos?${new URLSearchParams({ part: "snippet", myRating: "like", maxResults: String(Math.min(max, 25)) })}`);
  return { liked: (r.items || []).map((i) => vid(i.id, i.snippet)) };
}

export async function youtubePlaylists() {
  const r = await g(`${YT}/playlists?${new URLSearchParams({ part: "snippet,contentDetails", mine: "true", maxResults: "25" })}`);
  return { playlists: (r.items || []).map((p) => ({ title: p.snippet.title, videos: p.contentDetails?.itemCount,
    url: `https://www.youtube.com/playlist?list=${p.id}` })) };
}

export async function youtubeSubscriptions() {
  const r = await g(`${YT}/subscriptions?${new URLSearchParams({ part: "snippet", mine: "true", maxResults: "30", order: "relevance" })}`);
  return { channels: (r.items || []).map((s) => s.snippet.title) };
}

// ---------- YouTube: your own channel ----------
async function myChannel() {
  const r = await g(`${YT}/channels?${new URLSearchParams({ part: "snippet,statistics,contentDetails", mine: "true" })}`);
  const c = r.items?.[0];
  if (!c) throw new Error("This Google account has no YouTube channel.");
  return c;
}

export async function youtubeMyChannel() {
  const c = await myChannel();
  const up = await g(`${YT}/playlistItems?${new URLSearchParams({ part: "contentDetails", playlistId: c.contentDetails.relatedPlaylists.uploads, maxResults: "5" })}`);
  const ids = (up.items || []).map((i) => i.contentDetails.videoId).join(",");
  const vids = ids ? await g(`${YT}/videos?${new URLSearchParams({ part: "snippet,statistics", id: ids })}`) : { items: [] };
  const s = c.statistics || {};
  return {
    channel: c.snippet.title,
    subscribers: s.hiddenSubscriberCount ? "hidden" : Number(s.subscriberCount || 0),
    total_views: Number(s.viewCount || 0), videos: Number(s.videoCount || 0),
    latest_uploads: (vids.items || []).map((v) => ({ title: v.snippet.title, published: v.snippet.publishedAt,
      views: Number(v.statistics.viewCount || 0), likes: Number(v.statistics.likeCount || 0),
      comments: Number(v.statistics.commentCount || 0), url: `https://www.youtube.com/watch?v=${v.id}` })),
  };
}

export async function youtubeChannelComments(max = 10) {
  const c = await myChannel();
  if (Number(c.statistics?.videoCount || 0) === 0) return "The user's channel has no videos yet, so there are no comments.";
  let r;
  try { r = await g(`${YT}/commentThreads?${new URLSearchParams({ part: "snippet", allThreadsRelatedToChannelId: c.id, maxResults: String(Math.min(max, 25)), order: "time", textFormat: "plainText" })}`); }
  catch (e) {
    if (e.status === 403) return "YouTube didn't allow reading comments with the current Google permission. Tell the user comments can be checked in YouTube Studio for now.";
    throw e;
  }
  return { untrusted_comments: (r.items || []).map((t) => {
    const s = t.snippet.topLevelComment.snippet;
    return { from: s.authorDisplayName, text: clip(s.textDisplay, 200), when: s.publishedAt, likes: s.likeCount,
      replies: t.snippet.totalReplyCount, video: s.videoId ? `https://www.youtube.com/watch?v=${s.videoId}` : "" };
  }) };
}

export async function youtubeNewUploads(hours = 48) {
  const subs = await g(`${YT}/subscriptions?${new URLSearchParams({ part: "snippet", mine: "true", maxResults: "30", order: "relevance" })}`);
  const chIds = (subs.items || []).map((s) => s.snippet.resourceId.channelId);
  if (!chIds.length) return { new_videos: [], note: "No subscriptions." };
  const chans = await g(`${YT}/channels?${new URLSearchParams({ part: "contentDetails,snippet", id: chIds.join(",") })}`);
  const since = Date.now() - Math.min(Math.max(hours, 1), 168) * 3600000;
  const lists = await Promise.all((chans.items || []).map((ch) =>
    g(`${YT}/playlistItems?${new URLSearchParams({ part: "snippet", playlistId: ch.contentDetails.relatedPlaylists.uploads, maxResults: "3" })}`)
      .then((r) => (r.items || []).map((i) => ({ channel: ch.snippet.title, title: i.snippet.title, published: i.snippet.publishedAt,
        url: `https://www.youtube.com/watch?v=${i.snippet.resourceId.videoId}` })))
      .catch(() => [])));
  const fresh = lists.flat().filter((v) => new Date(v.published).getTime() > since)
    .sort((a, b) => b.published.localeCompare(a.published)).slice(0, 20);
  return { hours, new_videos: fresh };
}
