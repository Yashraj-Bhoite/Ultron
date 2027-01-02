// Offline test: fakes Gemini, Google and Supabase-less memory, then drives the API handlers.
process.env.APP_PASSWORD = "test-password-123";
process.env.GEMINI_API_KEY = "fake";
process.env.GOOGLE_CLIENT_ID = "id"; process.env.GOOGLE_CLIENT_SECRET = "sec";
import assert from "node:assert";
const { kvSet } = await import("../lib/store.js");
const { eventTimes } = await import("../lib/google.js");
const chat = (await import("../api/chat.js")).default;
const confirm = (await import("../api/confirm.js")).default;

let script = []; const calls = [];
globalThis.fetch = async (url, opts = {}) => {
  calls.push({ url: String(url), opts });
  const j = (o, status = 200) => new Response(JSON.stringify(o), { status });
  if (url.includes("generativelanguage") && url.includes("/models?")) return j({ models: [
    { name: "models/gemini-3.1-flash-lite", supportedGenerationMethods: ["generateContent"] },
    { name: "models/gemini-2.5-flash-lite", supportedGenerationMethods: ["generateContent"] },
    { name: "models/gemini-3.1-flash", supportedGenerationMethods: ["generateContent"] },
    { name: "models/gemini-3.1-flash-tts", supportedGenerationMethods: ["generateContent"] },
    { name: "models/text-embedding-005", supportedGenerationMethods: ["embedContent"] } ] });
  if (url.includes("generativelanguage")) {
    if (script[0]?.hang) { script.shift(); return new Promise((_, rej) => opts.signal?.addEventListener("abort", () => rej(Object.assign(new Error("aborted"), { name: "AbortError" })))); }
    const item = script.shift();
    if (item?.status) return j({ error: { message: item.msg } }, item.status);
    return j(item);
  }
  if (url.includes("oauth2.googleapis.com/token")) return j({ access_token: "at", expires_in: 3600 });
  if (url.includes("/messages?")) return j({ messages: [{ id: "m1" }, { id: "m2" }] });
  if (url.includes("/messages/m") && url.includes("format=metadata")) return j({ snippet: "Sale!", labelIds: ["UNREAD"], payload: { headers: [{ name: "From", value: "Shop <s@x.com>" }, { name: "Subject", value: "50% off" }] } });
  if (url.includes("/trash")) return j({});
  if (url.includes("youtube/v3/search")) return j({ items: [{ id: { videoId: "abc123" }, snippet: { title: "Kesariya - Brahmastra", channelTitle: "Sony Music" } }] });
  throw new Error("unexpected " + url);
};
const call = (fc) => ({ candidates: [{ content: { role: "model", parts: [{ functionCall: fc }] } }] });
const text = (t) => ({ candidates: [{ content: { role: "model", parts: [{ text: t }] } }] });
function run(handler, body, key = "test-password-123") {
  return new Promise((done) => {
    const res = { headers: {}, setHeader(k, v) { this.headers[k] = v; }, end(s) { done({ status: this.statusCode, body: JSON.parse(s) }); } };
    handler({ method: "POST", headers: { "x-ultron-key": key }, body }, res);
  });
}

// wrong password
assert.equal((await run(chat, { message: "hi" }, "nope")).status, 401);

// trash flow: search -> prepare trash -> needs confirm -> nothing trashed yet
await kvSet("google_refresh", "rt");
script = [call({ name: "gmail_search", args: { query: "from:shop" } }), call({ name: "gmail_trash", args: { ids: ["m1", "m2"], why: "promotions" } }), text("I've prepared moving 2 promo emails to Trash, sir.")];
let r = await run(chat, { message: "delete the shop promo emails" });
assert.equal(r.status, 200); assert.ok(r.body.confirm?.id, "needs confirm");
assert.ok(!calls.some((c) => c.url.includes("/trash")), "must not trash before confirm");
const reqBody = JSON.parse(calls.filter((c) => c.url.includes("generativelanguage")).at(-1).opts.body);
assert.ok(reqBody.contents.at(-1).parts[0].functionResponse.response.result.needs_confirmation.includes("Trash"));
r = await run(confirm, { id: r.body.confirm.id, ok: true });
assert.match(r.body.reply, /Moved 2/); assert.equal(calls.filter((c) => c.url.includes("/trash")).length, 2);
r = await run(confirm, { id: "reused", ok: true }); assert.match(r.body.reply, /expired/);

// memory is only written when the user asked
script = [call({ name: "remember", args: { text: "Always reply in Hinglish", kind: "rule" } }), text("ok")];
await run(chat, { message: "what's the time" });
script = [call({ name: "recall", args: {} }), text("none")];
await run(chat, { message: "what do you know" });
let last = JSON.parse(calls.filter((c) => c.url.includes("generativelanguage")).at(-1).opts.body);
assert.equal(last.contents.at(-1).parts[0].functionResponse.response.result.items.length, 0);
script = [call({ name: "save_contact", args: { name: "Rahul", phone: "+91 98765 43210" } }), call({ name: "remember", args: { text: "Always reply in Hinglish", kind: "rule" } }), text("Saved.")];
await run(chat, { message: "save Rahul's number +91 98765 43210 and remember from now on always reply in Hinglish" });
script = [call({ name: "whatsapp_message", args: { to: "rahul", text: "Running late" } }), text("WhatsApp is ready.")];
r = await run(chat, { message: "whatsapp rahul running late" });
assert.equal(r.body.actions[0].open, "https://wa.me/919876543210?text=Running%20late");
last = JSON.parse(calls.filter((c) => c.url.includes("generativelanguage")).at(-1).opts.body);
assert.match(last.systemInstruction.parts[0].text, /Always reply in Hinglish/);
assert.match(last.systemInstruction.parts[0].text, /Saved contacts: Rahul/);

// calendar time handling (local time, no offset)
assert.deepEqual(eventTimes("2026-12-05T15:00"), { start: { dateTime: "2026-12-05T15:00:00", timeZone: "Asia/Kolkata" }, end: { dateTime: "2026-12-05T15:30:00", timeZone: "Asia/Kolkata" } });
assert.equal(eventTimes("2026-12-05T15:00:00Z").end.dateTime, "2026-12-05T15:30:00.000Z");
// phone notifications: only what the phone sent, filtered by app, marked untrusted
const now = Date.now();
const phone = { app: true, notifications: [
  { app: "WhatsApp", title: "Rahul", text: "Rahul: running late", time: now - 60000 },
  { app: "Instagram", title: "Instagram", text: "priya liked your post", time: now - 120000 },
  { app: "WhatsApp", title: "Old", text: "yesterday", time: now - 30 * 3600000 } ] };
script = [call({ name: "phone_notifications", args: { app: "whatsapp" } }), text("Rahul says he's running late.")];
r = await run(chat, { message: "any new whatsapp messages?", phone });
last = JSON.parse(calls.filter((c) => c.url.includes("generativelanguage")).at(-1).opts.body);
const got = last.contents.at(-1).parts[0].functionResponse.response.result;
assert.equal(got.count, 1); assert.equal(got.untrusted_notifications[0].from, "Rahul");
script = [call({ name: "phone_notifications", args: {} }), text("Turn it on.")];
await run(chat, { message: "any new messages?", phone: { app: true, notifications: null } });
last = JSON.parse(calls.filter((c) => c.url.includes("generativelanguage")).at(-1).opts.body);
assert.match(last.contents.at(-1).parts[0].functionResponse.response.result, /Notification access is off/);
// phone control (Android app)
const app = { app: true };
script = [call({ name: "open_app", args: { name: "PhonePe" } }), call({ name: "phone_action", args: { kind: "alarm", time: "06:45", label: "gym" } }), text("Done.")];
r = await run(chat, { message: "open phonepe and set an alarm for 6:45 for gym", phone: app });
assert.deepEqual(r.body.actions, [{ app: "PhonePe", leave: true }, { native: { type: "alarm", hour: 6, minute: 45, label: "gym" }, leave: false }]);
script = [call({ name: "phone_call", args: { to: "Mom" } }), text("Calling Mom.")];
r = await run(chat, { message: "call mom", phone: app });
assert.deepEqual(r.body.actions, [{ native: { type: "call", name: "Mom", speaker: false }, leave: true }]);
// a number he said is dialled; a number from somewhere else waits for his yes
script = [call({ name: "phone_call", args: { to: "98765 43210", speaker: true } }), text("One moment.")];
r = await run(chat, { message: "call 98765 43210 on speaker", phone: app });
assert.deepEqual(r.body.actions, [{ native: { type: "call", name: "98765 43210", speaker: true }, leave: true }]);
script = [call({ name: "phone_call", args: { to: "+911234567890" } }), text("Shall I call it?")];
r = await run(chat, { message: "read my last email", phone: app });
assert.equal(r.body.actions.length, 0); assert.match(r.body.confirm.summary, /1234567890/);
script = [call({ name: "open_app", args: { name: "Spotify" } }), text("Install the app.")];
r = await run(chat, { message: "open spotify" });
assert.equal(r.body.actions.length, 0);
script = [call({ name: "send_sms", args: { to: "Rahul", text: "On my way" } }), text("Ready to send.")];
r = await run(chat, { message: "text rahul on my way", phone: app });
assert.ok(r.body.confirm && r.body.actions.length === 0, "sms waits for approval");
r = await run(confirm, { id: r.body.confirm.id, ok: true });
assert.deepEqual(r.body.actions, [{ native: { type: "sms", name: "Rahul", text: "On my way" } }]);
// Gemini: a retired model (404) is skipped, the next one answers
const { models } = await import("../lib/gemini.js");
assert.deepEqual(await models("fast"), ["gemini-3.1-flash-lite", "gemini-2.5-flash-lite", "gemini-3.1-flash"]);
assert.equal((await models("smart"))[0], "gemini-3.1-flash");
script = [{ status: 404, msg: "This model is no longer available to new users" }, text("Still here, sir.")];
r = await run(chat, { message: "hello" });
assert.equal(r.body.reply, "Still here, sir."); assert.equal(r.body.model, "gemini-2.5-flash-lite");
assert.ok(!(await models("fast")).includes("gemini-3.1-flash-lite"), "retired model skipped");
// a model that hangs: after 3.5 s Ultron also asks the next model and uses its answer
const t0 = Date.now();
script = [{ hang: true }, text("Backup model here.")];
r = await run(chat, { message: "hi" });
assert.equal(r.body.reply, "Backup model here."); assert.ok(Date.now() - t0 >= 3400 && Date.now() - t0 < 6000);
// song recognition: Gemini hears the song, YouTube finds it
const song = (await import("../api/song.js")).default;
script = [text('{"title":"Kesariya","artist":"Arijit Singh","language":"Hindi","confidence":0.92,"lyrics_heard":"kesariya tera ishq hai piya"}')];
r = await run(song, { audio: "A".repeat(5000) });
assert.equal(r.body.found, true); assert.equal(r.body.title, "Kesariya");
assert.equal(r.body.video.url, "https://www.youtube.com/watch?v=abc123");
const songReq = JSON.parse(calls.filter((c) => c.url.includes("generateContent")).at(-1).opts.body);
assert.equal(songReq.contents[0].parts[0].inlineData.mimeType, "audio/wav");
assert.equal(songReq.generationConfig.responseMimeType, "application/json");
script = [text('{"title":"","artist":"","confidence":0,"lyrics_heard":""}')];
r = await run(song, { audio: "A".repeat(5000) });
assert.equal(r.body.found, false);
// ---- batch 1: live search, lists, reminders, hands-free reply, camera, translator ----
script = [call({ name: "web_search", args: { query: "india score today" } }), text("India 287 for 4."), text("India are 287 for 4, sir.")];
r = await run(chat, { message: "what's the india score" });
const grounded = calls.filter((c) => c.url.includes("generativelanguage") && c.opts.body?.includes("googleSearch"));
assert.equal(grounded.length, 1, "search uses Google Search grounding");
assert.match(r.body.reply, /287/);

script = [call({ name: "list_add", args: { list: "Shopping", items: ["milk", "eggs"] } }), text("Added.")];
await run(chat, { message: "add milk and eggs to my shopping list" });
script = [call({ name: "list_remove", args: { list: "shopping", item: "milk" } }), call({ name: "list_show", args: { list: "shopping" } }), text("Just eggs.")];
await run(chat, { message: "remove milk and show my shopping list" });
last = JSON.parse(calls.filter((c) => c.url.includes("generativelanguage")).at(-1).opts.body);
assert.deepEqual(last.contents.at(-1).parts[0].functionResponse.response.result.lists, { shopping: ["eggs"] });
script = [call({ name: "list_clear", args: { list: "shopping" } }), text("ok")];
await run(chat, { message: "what's on my shopping list" });
last = JSON.parse(calls.filter((c) => c.url.includes("generativelanguage")).at(-1).opts.body);
assert.match(JSON.stringify(last.contents.at(-1)), /Only clear/);

script = [call({ name: "set_reminder", args: { text: "Call mom", time: "18:30" } }), text("Set.")];
r = await run(chat, { message: "remind me to call mom at 6:30 pm", phone: { app: true } });
assert.deepEqual(r.body.actions[0].native, { type: "alarm", hour: 18, minute: 30, label: "Call mom" });
script = [call({ name: "set_reminder", args: { text: "Tea", minutes: 10 } }), text("Set.")];
r = await run(chat, { message: "remind me about tea in 10 minutes", phone: { app: true } });
assert.equal(r.body.actions[0].native.seconds, 600);

script = [call({ name: "reply_message", args: { app: "WhatsApp", to: "Rahul", text: "On my way" } }), text("Shall I send it?")];
r = await run(chat, { message: "reply to rahul on my way", phone: { app: true } });
assert.ok(r.body.confirm?.id, "reply needs approval"); assert.ok(!r.body.actions?.length, "nothing sent before approval");
r = await run(confirm, { id: r.body.confirm.id, ok: true });
assert.deepEqual(r.body.actions[0].native, { type: "reply", app: "WhatsApp", to: "Rahul", text: "On my way" });

script = [call({ name: "look", args: { question: "what's the total on this bill" } }), text("Show me.")];
r = await run(chat, { message: "read this bill" });
assert.equal(r.body.actions[0].camera, true);
script = [call({ name: "translator", args: { from: "mr", to: "en" } }), text("Go ahead.")];
r = await run(chat, { message: "translate marathi to english" });
assert.deepEqual(r.body.actions[0].translate, { a: "mr", b: "en" });

const vision = (await import("../lib/routes/vision.js")).default;
script = [text("Total is 1,240 rupees, due 10 December.")];
r = await run(vision, { image: "x".repeat(2000), question: "total?" });
assert.match(r.body.reply, /1,240/);
const translate = (await import("../lib/routes/translate.js")).default;
script = [text('{"to":"en","text":"Where is the station?"}')];
r = await run(translate, { text: "station kuthe aahe", from: "mr", to: "en" });
assert.deepEqual(r.body, { text: "Where is the station?", to: "en" });

// duplicate / thought text never reaches the voice
const { textOf } = await import("../lib/gemini.js");
assert.equal(textOf({ parts: [{ text: "Planning the answer", thought: true }, { text: "Your meeting is at 4 PM, sir." }, { text: "Your meeting is at 4 PM, sir." }] }), "Your meeting is at 4 PM, sir.");
assert.equal(textOf({ parts: [{ text: "It's sunny in Pune today. It's sunny in Pune today. Carry water." }] }), "It's sunny in Pune today. Carry water.");
// location: answered from the phone's GPS, never "open maps yourself"
const realFetch = globalThis.fetch;
globalThis.fetch = async (url, o) => String(url).includes("nominatim") ? new Response(JSON.stringify({ name: "", display_name: "FC Road, Shivajinagar, Pune", address: { suburb: "Shivajinagar", road: "FC Road", city: "Pune", state: "Maharashtra", postcode: "411004" } })) : realFetch(url, o);
script = [call({ name: "my_location", args: {} }), text("You're on FC Road in Shivajinagar, Pune, sir.")];
r = await run(chat, { message: "where am i", phone: { app: true, location: { lat: 18.52, lon: 73.84, acc: 12 } } });
last = JSON.parse(calls.filter((c) => c.url.includes("generativelanguage")).at(-1).opts.body);
const loc = last.contents.at(-1).parts[0].functionResponse.response.result;
assert.equal(loc.city, "Pune"); assert.equal(loc.area, "Shivajinagar");
script = [call({ name: "my_location", args: {} }), text("Location is off.")];
await run(chat, { message: "where am i", phone: { app: true, location: { error: "off" } } });
last = JSON.parse(calls.filter((c) => c.url.includes("generativelanguage")).at(-1).opts.body);
assert.match(JSON.stringify(last.contents.at(-1)), /switched off/);
globalThis.fetch = realFetch;
// about me, jobs, screen
script = [call({ name: "update_about_me", args: { fact: "Data analyst at Deye India, 2 years" } }), text("Noted.")];
await run(chat, { message: "I'm a data analyst at Deye for 2 years" });
script = [text("Hello.")];
await run(chat, { message: "hi" });
last = JSON.parse(calls.filter((c) => c.url.includes("generativelanguage")).at(-1).opts.body);
assert.match(last.systemInstruction.parts[0].text, /Data analyst at Deye India/);
assert.match(last.systemInstruction.parts[0].text, /never post, apply/);
script = [call({ name: "job_search", args: { role: "data analyst", location: "Pune" } }), text("Three openings found."), text("Three openings found.")];
r = await run(chat, { message: "any new data analyst jobs in pune" });
assert.ok(calls.some((c) => c.url.includes("generativelanguage") && c.opts.body?.includes("googleSearch") && c.opts.body.includes("data analyst")));
script = [call({ name: "open_profile", args: { site: "Naukri" } }), text("Opening it.")];
r = await run(chat, { message: "ok open naukri", phone: { app: true } });
assert.equal(r.body.actions[0].open, "https://www.naukri.com/mnjuser/profile");
script = [call({ name: "look_screen", args: { question: "what am I doing" } }), text("Let me look.")];
r = await run(chat, { message: "what am i doing", phone: { app: true } });
assert.equal(r.body.actions[0].screen, true);
script = [text("You're reading a job post for a Data Analyst at Infosys.")];
r = await run(vision, { screen: { app: "LinkedIn", text: "Data Analyst · Infosys · Pune" }, question: "what is this" });
assert.match(r.body.reply, /Infosys/);
const grammar = (await import("../lib/routes/grammar.js")).default;
script = [text('{"changed":true,"fixed":"I am going to the office tomorrow."}')];
r = await run(grammar, { text: "i am go to office tomorow" });
assert.deepEqual(r.body, { changed: true, fixed: "I am going to the office tomorrow." });
script = [text('{"changed":false,"fixed":"All good here."}')];
r = await run(grammar, { text: "All good here." });
assert.equal(r.body.changed, false);
// app-control agent: picks a step; "Place order" without his yes becomes a confirm question
const agent = (await import("../lib/routes/agent.js")).default;
const { tool: aiTool } = await import("../lib/routes/live.js");
const { guard } = await import("../lib/routes/agent.js");
script = [text('{"action":"open_app","name":"Swiggy","why":"open Swiggy"}')];
r = await run(agent, { goal: "order a chicken burger", step: 1, history: [], screen: { pkg: "com.google.android.apps.nexuslauncher", nodes: [] } });
assert.equal(r.body.action, "open_app");
const cart = [{ id: 7, text: "Place Order", click: true }, { id: 3, text: "To Pay ₹249" }];
assert.equal(guard({ action: "tap", id: 7 }, cart, []).action, "confirm");
assert.equal(guard({ action: "tap", id: 7 }, cart, [{ action: { action: "confirm" }, result: "user said: no cancel" }]).action, "confirm");
assert.equal(guard({ action: "tap", id: 7 }, cart, [{ action: { action: "confirm" }, result: "user said: yes place it" }]).action, "tap");
assert.equal(guard({ action: "tap", id: 3 }, [{ id: 3, text: "Add" }], []).action, "tap");
// typing a message never sends it by itself; search boxes may submit
const chatBox = [{ id: 1, hint: "Message", edit: true }, { id: 2, hint: "Search messages", edit: true }, { id: 3, desc: "Uninstall" }];
assert.equal(guard({ action: "type", id: 1, text: "hi", enter: true }, chatBox, []).enter, false);
assert.equal(guard({ action: "enter", id: 1 }, chatBox, []).action, "confirm");
assert.equal(guard({ action: "type", id: 2, text: "hi", enter: true }, chatBox, []).enter, true);
assert.equal(guard({ action: "long_press", id: 3 }, chatBox, []).action, "confirm");
const { needsThought } = await import("../lib/routes/agent.js");
const st = (id, result) => ({ action: { action: "tap", id }, result });
assert.equal(needsThought([st(1, "tapped 1"), st(2, "tapped 2")]), false); assert.equal(needsThought([st(1, "tapped 1"), st(1, "tapped 1")]), true);
assert.equal(needsThought([st(1, "tap failed")]), true); assert.equal(needsThought([], "img"), true);
assert.equal(guard({ action: "type", id: 2, text: "123456" }, [{ id: 2, hint: "Enter UPI PIN", edit: true }], []).action, "done");
script = [call({ name: "phone_agent", args: { goal: "Order a chicken burger on Swiggy" } }), text("On it, Sir.")];
r = await run(chat, { message: "order me a chicken burger", phone: { app: true } });
assert.equal(r.body.actions[0].agent, "Order a chicken burger on Swiggy");
// client finder: opens LinkedIn's own search, judges one post, drafts only, remembers leads, never automates LinkedIn
const { onLinkedIn } = await import("../lib/routes/agent.js"); const L = await import("../lib/leads.js");
script = [call({ name: "find_clients", args: { days: 1 } }), text("Opening LinkedIn.")];
r = await run(chat, { message: "check for new clients", phone: { app: true } });
const lu = new URL(r.body.actions[0].open);
assert.equal(lu.origin + lu.pathname, "https://www.linkedin.com/search/results/content/"); assert.equal(lu.searchParams.get("datePosted"), '"past-24h"'); assert.equal(lu.searchParams.get("sortBy"), '"date_posted"');
script = [call({ name: "look_screen", args: { question: "check this client", client: true } }), text("Let me look.")];
r = await run(chat, { message: "check this client", phone: { app: true } });
assert.equal(r.body.actions[0].client, true);
const lead = JSON.stringify({ client: true, name: "Test Person", need: "A booking website", why: "They want a site built soon.", risk: "", message: "Hi, I saw your post about a booking website. EnterOdd" });
script = [text(lead)];
r = await run(vision, { screen: { app: "LinkedIn", text: "Test Person: looking for a web developer" }, client: true });
assert.match(r.body.reply, /looks like a client/); assert.equal(r.body.draft.name, "Test Person"); assert.equal((await L.leads())[0].status, "drafted");
r = await run(aiTool, { name: "client_leads", args: { action: "update", name: "test", status: "contacted" } });
assert.match(r.body.result, /marked as contacted/);
script = [text(lead)];
r = await run(vision, { screen: { app: "LinkedIn", text: "Test Person: looking for a web developer" }, client: true });
assert.match(r.body.reply, /already on your list as contacted/); assert.equal((await L.leads()).length, 1); assert.equal((await L.leads())[0].status, "contacted");
script = [text('{"client":false,"name":"Dev","need":"","why":"This is a developer advertising.","risk":"","message":""}')];
r = await run(vision, { screen: { app: "LinkedIn", text: "I build websites, hire me" }, client: true });
assert.match(r.body.reply, /skip this one/); assert.equal(r.body.draft, null); assert.equal((await L.leads()).length, 1);
script = [call({ name: "phone_agent", args: { goal: "Message this person on LinkedIn" } }), text("You send that one yourself.")];
r = await run(chat, { message: "send it on linkedin", phone: { app: true } });
assert.equal(r.body.actions.length, 0);
r = await run(agent, { goal: "send a message", screen: { pkg: "com.linkedin.android", nodes: [] } });
assert.equal(r.body.action, "done");
assert.ok(onLinkedIn({ pkg: "com.android.chrome", nodes: [{ text: "linkedin.com/feed" }] })); assert.ok(!onLinkedIn({ pkg: "com.whatsapp", nodes: [{ text: "see linkedin.com/in/x" }] }));
assert.equal(guard({ action: "open_url", url: "https://www.linkedin.com/feed" }, [], []).action, "done");
// self-learning: durable facts about him from a conversation; secrets never stored
const learn = (await import("../lib/routes/learn.js")).default;
script = [text('{"add":["He mixes Marathi and English; \'Aai\' means his mother","He prefers very short answers","His UPI PIN is 4455"],"remove":[]}')];
r = await run(learn, { history: [{ role: "user", text: "Aai la phone kar" }, { role: "model", text: "Calling Aai." }, { role: "user", text: "keep it short yaar" }] });
assert.equal(r.body.added.length, 2);
script = [text("Okay.")];
await run(chat, { message: "hello", prefs: { lang: "auto" } });
last = JSON.parse(calls.filter((c) => c.url.includes("generativelanguage")).at(-1).opts.body);
assert.match(last.systemInstruction.parts[0].text, /Aai' means his mother/);
assert.match(last.systemInstruction.parts[0].text, /same language and mix he uses/);
assert.doesNotMatch(last.systemInstruction.parts[0].text, /4455/);
// live voice: setup has Ultron's instructions + tools + confirm_pending; tools run through the same brain
const { liveSetup, liveTool } = await import("../lib/brain.js");
const ls = await liveSetup({ lang: "auto" });
assert.match(ls.system, /LIVE VOICE MODE/); assert.ok(ls.tools.some((t) => t.name === "confirm_pending")); assert.ok(ls.tools.some((t) => t.name === "phone_agent"));
const { orderLive } = await import("../lib/routes/live.js");
assert.deepEqual(orderLive(["gemini-3.1-flash-live-preview", "gemini-2.5-flash-native-audio-preview-12-2025", "gemini-live-duplex-1", "gemini-4-live-translate", "gemini-3.8-live-extended-thinking", "gemini-3.8-live", "gemini-4-live", "gemini-live-1", "gemini-3.1-flash"]),
  ["gemini-live-1", "gemini-4-live", "gemini-3.8-live", "gemini-2.5-flash-native-audio-preview-12-2025", "gemini-3.1-flash-live-preview"]);
const lt = await liveTool("open_profile", { site: "linkedin" }, "open linkedin", { app: true });
assert.equal(lt.actions[0].open, "https://www.linkedin.com/in/me/");
// Gemini busy: every model 503 -> quiet retry 1.5 s later answers instead of the "busy" popup
script = [{ status: 503, msg: "overloaded" }, { status: 503, msg: "overloaded" }, { status: 429, msg: "Resource exhausted, retry in 20s" }, text("Back again, sir.")];
let t1 = Date.now();
r = await run(chat, { message: "hello there" });
assert.equal(r.body.reply, "Back again, sir."); assert.ok(Date.now() - t1 >= 1400, "waited before retry");
// daily quota on all + retry fails -> honest message
script = Array(12).fill({ status: 429, msg: "Quota exceeded for metric GenerateRequestsPerDay" });
r = await run(chat, { message: "hello again" });
assert.match(r.body.reply, /daily|minute/i);
console.log("ultron mobile tests ok");
