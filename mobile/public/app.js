// Ultron Mobile front end: tap-to-talk, hands-free wake word "Ultron" (30 s follow-up),
// spoken replies, and Confirm/Cancel for anything that sends, posts or deletes.
const $ = (id) => document.getElementById(id);
const store = {
  get pw() { return localStorage.getItem("ultron_pw") || ""; },
  set pw(v) { localStorage.setItem("ultron_pw", v); },
  get history() { try { return JSON.parse(localStorage.getItem("ultron_history") || "[]"); } catch { return []; } },
  set history(v) { localStorage.setItem("ultron_history", JSON.stringify(v.slice(-20))); },
  get speak() { return localStorage.getItem("ultron_speak") !== "0"; },
  set speak(v) { localStorage.setItem("ultron_speak", v ? "1" : "0"); },
};

const WAKE = /\b(hey\s+)?(ultron|ultra|altron|alteron|electron|ultran)\b[\s,.!?]*/i;
const YES = /^(yes|yeah|yep|confirm|do it|go ahead|send it|post it|haan|ha|ok(ay)?)\b/i;
const NO = /^(no|nope|cancel|stop|don'?t|nahi|mat)\b/i;
const GREET = ["Yes sir?", "At your service, sir.", "I'm listening, sir.", "Go ahead, sir.", "Ready when you are."];
const FOLLOW_MS = 30000;

let busy = false, speaking = false, handsFree = false, awakeUntil = 0, pending = null, rec = null, recActive = false;

// ---------- UI ----------
function setOrb(mode) {
  const orb = $("orb");
  orb.className = "orb" + (mode ? ` ${mode}` : "") + (handsFree && Date.now() < awakeUntil && !mode ? " awake" : "");
}
function hint(t) { $("hint").textContent = t; }
function linkify(text) {
  const esc = text.replace(/[&<>"]/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;" }[c]));
  return esc.replace(/(https?:\/\/[^\s<]+)/g, '<a href="$1" target="_blank" rel="noopener">$1</a>');
}
function add(role, text, err = false) {
  const div = document.createElement("div");
  div.className = `msg ${role}${err ? " err" : ""}`;
  div.innerHTML = linkify(text);
  $("log").appendChild(div);
  $("log").scrollTop = $("log").scrollHeight;
  return div;
}
function addOpenButton(url) {
  const b = document.createElement("button");
  b.textContent = url.startsWith("tel:") ? `📞 Call ${url.slice(4)}` : url.includes("wa.me") ? "Open WhatsApp" : "▶ Open";
  b.onclick = () => openUrl(url, true);
  $("log").appendChild(b);
  $("log").scrollTop = $("log").scrollHeight;
}
function openUrl(url, fromTap = false) {
  if (url.startsWith("tel:")) { location.href = url; return true; }
  const w = window.open(url, "_blank", "noopener");
  if (!w && fromTap) location.href = url;
  return Boolean(w);
}

// ---------- speech out ----------
let voice = null;
function pickVoice() {
  const vs = speechSynthesis.getVoices();
  voice = vs.find((v) => /en-IN/i.test(v.lang) && /male|ravi|hemant/i.test(v.name)) || vs.find((v) => /en-GB/i.test(v.lang) && /male|daniel/i.test(v.name))
    || vs.find((v) => /en-IN/i.test(v.lang)) || vs.find((v) => /^en/i.test(v.lang)) || null;
}
if ("speechSynthesis" in window) { pickVoice(); speechSynthesis.onvoiceschanged = pickVoice; }

function say(text) {
  return new Promise((done) => {
    if (!store.speak || !("speechSynthesis" in window) || !text) return done();
    stopListening();
    speechSynthesis.cancel();
    const u = new SpeechSynthesisUtterance(text.replace(/https?:\/\/\S+/g, "").slice(0, 600));
    if (voice) u.voice = voice;
    u.rate = 1.05;
    speaking = true; setOrb("speaking");
    const end = () => { speaking = false; setOrb(); done(); resumeHandsFree(); };
    u.onend = end; u.onerror = end;
    speechSynthesis.speak(u);
  });
}

// ---------- server ----------
async function api(path, payload) {
  const r = await fetch(path, {
    method: payload ? "POST" : "GET",
    headers: { "Content-Type": "application/json", "x-ultron-key": store.pw },
    body: payload ? JSON.stringify(payload) : undefined,
  });
  const data = await r.json().catch(() => ({ error: `Server error ${r.status}` }));
  if (r.status === 401 || r.status === 500) throw new Error(data.error || "Not allowed");
  return data;
}

async function ask(text) {
  text = text.trim();
  if (!text || busy) return;
  if (!store.pw) { $("settings").showModal(); return; }
  if (pending && YES.test(text)) return decide(true);
  if (pending && NO.test(text)) return decide(false);
  if (pending) decide(false, true);
  add("user", text);
  $("input").value = "";
  busy = true; setOrb("thinking"); hint("Thinking…"); stopListening();
  try {
    const out = await api("/api/chat", { message: text, history: store.history });
    store.history = [...store.history, { role: "user", text }, { role: "model", text: out.reply }];
    add("model", out.reply, out.error);
    for (const a of out.actions || []) if (a.open && !openUrl(a.open)) addOpenButton(a.open);
    if (out.confirm) showConfirm(out.confirm);
    awakeUntil = Date.now() + FOLLOW_MS;
    busy = false; hint(handsFree ? "Listening for you…" : "Tap the orb and speak");
    await say(out.reply);
  } catch (e) {
    add("model", e.message, true);
    if (/password/i.test(e.message)) $("settings").showModal();
  } finally {
    busy = false; setOrb(); resumeHandsFree();
  }
}

function showConfirm(c) {
  pending = c;
  $("confirmText").textContent = c.summary;
  $("confirm").hidden = false;
}
async function decide(ok, silent = false) {
  const p = pending;
  pending = null; $("confirm").hidden = true;
  if (!p) return;
  try {
    const out = await api("/api/confirm", { id: p.id, ok });
    if (!silent) { add("model", out.reply); await say(out.reply); }
  } catch (e) { add("model", e.message, true); }
}
$("confirmYes").onclick = () => decide(true);
$("confirmNo").onclick = () => decide(false);

// ---------- speech in ----------
const SR = window.SpeechRecognition || window.webkitSpeechRecognition;

function stopListening() {
  if (rec && recActive) { try { rec.abort(); } catch { /* ignore */ } }
  recActive = false;
}

function listen({ continuous }) {
  if (!SR) { hint("Voice needs Chrome on Android. You can still type."); return; }
  if (recActive || speaking || busy) return;
  rec = new SR();
  rec.lang = "en-IN";
  rec.interimResults = true;
  rec.continuous = continuous;
  rec.maxAlternatives = 1;
  rec.onstart = () => { recActive = true; if (!continuous || Date.now() < awakeUntil) setOrb("listening"); };
  rec.onresult = (ev) => {
    let finalText = "", interim = "";
    for (let i = ev.resultIndex; i < ev.results.length; i++) {
      const t = ev.results[i][0].transcript;
      if (ev.results[i].isFinal) finalText += t; else interim += t;
    }
    if (interim && (!continuous || Date.now() < awakeUntil || WAKE.test(interim))) $("input").value = interim.trim();
    if (finalText) heard(finalText.trim(), continuous);
  };
  rec.onerror = (ev) => {
    if (ev.error === "not-allowed") { hint("Allow microphone access for this site."); handsFree = false; updateHandsFree(); }
  };
  rec.onend = () => { recActive = false; if (!busy && !speaking) setOrb(); resumeHandsFree(); };
  try { rec.start(); } catch { recActive = false; }
}

function heard(text, continuous) {
  if (!continuous) return ask(text);
  const awake = Date.now() < awakeUntil;
  if (WAKE.test(text)) {
    const rest = text.replace(WAKE, "").trim();
    awakeUntil = Date.now() + FOLLOW_MS;
    if (rest.length > 1) return ask(rest);
    $("input").value = "";
    return say(GREET[Math.floor(Math.random() * GREET.length)]);
  }
  if (awake) return ask(text);
  $("input").value = ""; // background talk without the wake word: ignore
}

function resumeHandsFree() {
  if (!handsFree || busy || speaking) return;
  setTimeout(() => {
    if (handsFree && !busy && !speaking && !recActive) {
      hint(Date.now() < awakeUntil ? "Listening… (30 s)" : 'Say "Ultron" to wake me');
      listen({ continuous: true });
    }
  }, 350);
}

function updateHandsFree() {
  $("handsFree").textContent = `Hands-free: ${handsFree ? "on" : "off"}`;
  $("handsFree").setAttribute("aria-pressed", String(handsFree));
}
$("handsFree").onclick = () => {
  handsFree = !handsFree;
  updateHandsFree();
  if (handsFree) { awakeUntil = 0; resumeHandsFree(); } else { stopListening(); hint("Tap the orb and speak"); setOrb(); }
};

$("orb").onclick = () => {
  if (speaking) { speechSynthesis.cancel(); return; }
  if (busy) return;
  stopListening();
  awakeUntil = Date.now() + FOLLOW_MS;
  hint("Listening…");
  setTimeout(() => listen({ continuous: false }), 120);
};
$("form").onsubmit = (e) => { e.preventDefault(); ask($("input").value); };
setInterval(() => { if (handsFree && !busy && !speaking && recActive) setOrb(Date.now() < awakeUntil ? "listening" : ""); }, 1000);

// ---------- settings ----------
async function refreshStatus() {
  if (!store.pw) { $("state").textContent = "set password"; return; }
  try {
    const s = await api("/api/status");
    const tick = (b) => (b ? "✓" : "✗");
    $("status").textContent =
      `Gemini ${tick(s.gemini)}   Memory: ${s.memory}${s.memories != null ? ` (${s.memories} items)` : ""}\n` +
      `Google ${s.google ? "✓ connected" : s.googleApp ? "✗ tap Connect Google" : "✗ not set up"}\n` +
      `Instagram ${tick(s.instagram)}   Facebook ${tick(s.facebook)}   Telegram ${tick(s.telegram)}` +
      (s.memoryError ? `\nMemory problem: ${s.memoryError}` : "");
    $("state").textContent = s.gemini ? "online" : "Gemini key missing";
  } catch (e) {
    $("status").textContent = e.message;
    $("state").textContent = "check password";
  }
}
$("openSettings").onclick = () => { $("pw").value = store.pw; $("speak").checked = store.speak; $("settings").showModal(); refreshStatus(); };
$("closeSettings").onclick = () => $("settings").close();
$("savePw").onclick = () => { store.pw = $("pw").value.trim(); refreshStatus(); };
$("speak").onchange = () => { store.speak = $("speak").checked; };
$("clearChat").onclick = () => { store.history = []; $("log").innerHTML = ""; };
$("connectGoogle").onclick = async () => {
  try { const { url, error } = await api("/api/google-auth"); if (url) location.href = url; else $("status").textContent = error; }
  catch (e) { $("status").textContent = e.message; }
};

// restore recent conversation
for (const h of store.history.slice(-10)) add(h.role, h.text);
if (!store.pw) $("settings").showModal();
refreshStatus();
if ("serviceWorker" in navigator) navigator.serviceWorker.register("/sw.js").catch(() => {});
