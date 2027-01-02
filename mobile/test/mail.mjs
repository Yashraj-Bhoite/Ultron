// Offline test: two fake Gmail accounts. Search covers both, drafts land in the right one, and nothing is ever sent.
process.env.APP_PASSWORD = "test-password-123"; process.env.GEMINI_API_KEY = "fake";
process.env.GOOGLE_CLIENT_ID = "id"; process.env.GOOGLE_CLIENT_SECRET = "sec";
import assert from "node:assert";
const G = await import("../lib/google.js");
const { kvSet, kvGet } = await import("../lib/store.js");
const { checkMail } = await import("../lib/mail.js");

const msg = (id, from, at, headers = {}, thread = []) => ({ id, from, at, headers, thread });
const box = {
  main: { email: "me@x.test", mail: [msg("a1", "Asha <asha@c.test>", 3), msg("a2", "Shop <no-reply@shop.test>", 2)], drafts: [] },
  work: { email: "work@x.test", mail: [msg("b1", "Ravi <ravi@c.test>", 4, { "Reply-To": "ravi2@c.test\r\nBcc: evil@c.test" }), msg("b2", "News <n@c.test>", 1, { "List-Unsubscribe": "<x>" }),
    msg("b3", "Old <old@c.test>", 0, {}, [{ id: "zz", labelIds: ["SENT"] }]), msg("b4", "Work <work@x.test>", 0)], drafts: [] },
};
const jwt = (email) => `x.${Buffer.from(JSON.stringify({ email })).toString("base64url")}.y`;
const urls = []; let prompts = [], expired = "", reply = { reply: true, gist: "asks for a quote", body: "Hello,\nThanks.\nYashraj" };
globalThis.fetch = async (url, o = {}) => {
  url = String(url); urls.push(url);
  const j = (x, status = 200) => new Response(JSON.stringify(x), { status });
  if (url.includes("/token")) {
    const p = new URLSearchParams(o.body), who = p.get("code") || p.get("refresh_token");
    if (who === expired) return j({ error: "invalid_grant", error_description: "Token has been expired or revoked." }, 400);
    return j({ access_token: who, refresh_token: who, id_token: jwt(box[who].email), expires_in: 3600 });
  }
  if (url.includes("generativelanguage") && url.includes("/models?")) return j({ models: [{ name: "models/gemini-3.1-flash-lite", supportedGenerationMethods: ["generateContent"] }] });
  if (url.includes("generativelanguage")) { prompts.push(JSON.parse(o.body)); return j({ candidates: [{ content: { role: "model", parts: [{ text: JSON.stringify(reply) }] } }] }); }
  const me = box[o.headers.Authorization.slice(7)];
  if (url.endsWith("/profile")) return j({ emailAddress: me.email });
  if (url.includes("/messages?")) return j({ messages: me.mail.map(({ id }) => ({ id })) });
  if (url.endsWith("/drafts")) { me.drafts.push(JSON.parse(o.body).message); return j({}); }
  if (url.endsWith("/trash")) { me.trashed = [...(me.trashed || []), url]; return j({}); }
  const id = /\/(?:messages|threads)\/([^/?]+)/.exec(url)[1], m = me.mail.find((x) => x.id === id);
  if (url.includes("/threads/")) return j({ messages: [{ id, labelIds: ["INBOX"] }, ...m.thread] });
  if (!m) return j({ error: { message: "Not Found" } }, 404);
  return j({ id, threadId: id, internalDate: String(m.at), snippet: "hi", labelIds: ["UNREAD"], payload: { mimeType: "text/plain", body: { data: Buffer.from("Can you build my site?").toString("base64url") },
    headers: Object.entries({ From: m.from, Subject: "Website", "Message-ID": `<${id}@c.test>`, ...m.headers }).map(([name, value]) => ({ name, value })) } });
};

// connected before this version: no address stored yet
await kvSet("google_refresh", "main");
assert.equal((await G.gmailSearch()).emails[0].account, undefined, "one account looks as before");
await G.exchangeCode("work", "r"); await G.exchangeCode("main", "r"); // reconnecting the main one adds nothing
assert.deepEqual((await G.accountList()).map((a) => [a.email, a.main, a.ok]), [["me@x.test", true, true], ["work@x.test", false, true]]);
assert.ok(!JSON.stringify(await G.accountList()).includes("refresh"));

const s = await G.gmailSearch("is:unread", 8);
assert.deepEqual(s.emails.slice(0, 2).map((e) => [e.account, e.id.includes(".")]), [["work@x.test", true], ["me@x.test", false]]);
assert.ok((await G.gmailSearch("is:unread", 8, "work")).emails.every((e) => e.account === "work@x.test"));
await G.gmailTrash([s.emails[0].id, "a1"]);
assert.equal(box.work.trashed.length, 1); assert.equal(box.main.trashed.length, 1);

// drafts: only for the two people who wrote, each in its own account and thread
let r = await checkMail();
assert.deepEqual(r.drafts.map((d) => d.from), ["Ravi", "Asha"]); assert.equal(prompts.length, 2);
assert.equal(box.work.drafts.length, 1); assert.equal(box.main.drafts.length, 1); assert.equal(box.work.drafts[0].threadId, "b1");
const raw = Buffer.from(box.work.drafts[0].raw, "base64url").toString();
assert.match(raw, /In-Reply-To: <b1@c\.test>/); assert.ok(!/^Bcc:/m.test(raw), "a header can't add a recipient");
r = await checkMail(); assert.equal(r.drafts.length, 0); assert.equal(prompts.length, 2, "handled mail isn't read twice");
await kvSet("mail_lock", Date.now() + 5000); assert.equal((await checkMail()).busy, true); await kvSet("mail_lock", 0);
await kvSet("mail_seen", []); reply = { reply: false, body: "x" }; assert.equal((await checkMail()).drafts.length, 0);
assert.ok(!urls.some((u) => u.includes("/send")), "nothing is ever sent");

// one expired account doesn't hide the other
expired = "work"; const now = Date.now; Date.now = () => now() + 2 * 3600000;
const half = await G.gmailSearch(); assert.ok(half.emails.length); assert.match(half.problems[0], /work@x\.test/);
assert.equal((await G.accountList())[1].ok, false); expired = ""; await G.exchangeCode("work", "r"); assert.equal((await G.accountList())[1].ok, true);
Date.now = now;
await assert.rejects(G.removeAccount("me@x.test")); await G.removeAccount("work@x.test"); assert.equal((await kvGet("google_more")).length, 0);
console.log("mail: ok");
