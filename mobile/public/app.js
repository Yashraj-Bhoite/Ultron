// Ultron Mobile v2: animated reactor, hands-free wake word, spoken replies, approvals,
// and a Control Center (settings) whose choices shape both the app and Ultron's brain.
const $ = (id) => document.getElementById(id);
const NATIVE = window.UltronNative || null; // present inside the Ultron Android app
const $$ = (sel, root = document) => [...root.querySelectorAll(sel)];

// ---------------- settings ----------------
const DEFAULTS = {
  autoDraft: true, bgWake: true, accent: "cyan", chips: true, calm: false, title: "Sir", haptics: true, sounds: true,
  speak: true, voice: "", rate: 1, pitch: 0.75, recLang: "en-IN", autoSend: true,
  cloudVoice: true, tVoice: "en-US-ChristopherNeural", depth: -12, tRate: -6, fx: 1,
  wake: "ultron, hey ultron", follow: 60, autoHF: false, greet: true, voiceConfirm: true,
  style: "balanced", lang: "english", brain: "auto", context: 12, memKind: "rule", grammar: true, learn: true, bargeIn: true, liveMode: true, liveVoice: "Charon", killed: false,
};
const ACCENTS = {
  cyan: ["0 224 255", "122 92 255", "Arc"], red: ["255 45 85", "255 140 40", "Ultron"], violet: ["168 110 255", "60 140 255", "Nebula"],
  gold: ["255 196 60", "255 110 60", "Stark"], green: ["40 255 170", "0 190 255", "Matrix"],
};
const prefs = (() => {
  try { return { ...DEFAULTS, ...JSON.parse(localStorage.getItem("ultron_prefs") || "{}") }; } catch { return { ...DEFAULTS }; }
})();
prefs.follow = Math.max(60, Number(prefs.follow) || 60);
if (!prefs.langV2) { prefs.lang = "auto"; prefs.langV2 = true; try { localStorage.setItem("ultron_prefs", JSON.stringify(prefs)); } catch { /* private mode */ } } // replies match how he talks
const savePrefs = () => localStorage.setItem("ultron_prefs", JSON.stringify(prefs));
const store = {
  get pw() { return localStorage.getItem("ultron_pw") || ""; },
  set pw(v) { localStorage.setItem("ultron_pw", v); },
  get history() { try { return JSON.parse(localStorage.getItem("ultron_history") || "[]"); } catch { return []; } },
  set history(v) { localStorage.setItem("ultron_history", JSON.stringify(v.slice(-40))); },
};
const diag = { model: "—", ms: "—", tools: "—", google: "—", memory: "—" };
const events = [];
function logEvent(msg) {
  const t = new Date().toLocaleTimeString("en-IN", { hour: "2-digit", minute: "2-digit", second: "2-digit" });
  events.push(`${t}  ${msg}`); if (events.length > 30) events.shift();
}
window.__ultronLog = logEvent;

// ---------------- small helpers ----------------
function toast(text) {
  const t = $("toast");
  t.textContent = text; t.classList.add("on");
  clearTimeout(toast.t); toast.t = setTimeout(() => t.classList.remove("on"), 2400);
}
function buzz(ms = 12) { if (prefs.haptics && navigator.vibrate) navigator.vibrate(ms); }
let actx, actxRest;
// An open audio output keeps the phone's sound hardware awake even in silence, so close it a few seconds after the last sound.
function restAudio() {
  clearTimeout(actxRest);
  actxRest = setTimeout(() => { if (speaking) restAudio(); else if (actx?.state === "running") actx.suspend().catch(() => {}); }, 5000);
}
function chime(kind) {
  if (!prefs.sounds) return;
  try {
    audioCtx();
    const notes = { wake: [660, 990], listen: [880], done: [990, 660], error: [220, 180], sleep: [520, 390] }[kind] || [800];
    notes.forEach((f, i) => {
      const o = actx.createOscillator(), g = actx.createGain(), t = actx.currentTime + i * 0.09;
      o.type = "sine"; o.frequency.value = f;
      g.gain.setValueAtTime(0, t); g.gain.linearRampToValueAtTime(0.06, t + 0.015); g.gain.exponentialRampToValueAtTime(0.0001, t + 0.22);
      o.connect(g).connect(actx.destination); o.start(t); o.stop(t + 0.25);
    });
  } catch { /* audio not allowed yet */ }
}
const esc = (s) => String(s).replace(/[&<>"]/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;" }[c]));
const linkify = (s) => esc(s).replace(/(https?:\/\/[^\s<]+)/g, '<a href="$1" target="_blank" rel="noopener">$1</a>');
function wakeRe() {
  const words = String(prefs.wake || "ultron").split(",").map((w) => w.trim().toLowerCase()).filter(Boolean)
    .map((w) => w.replace(/[.*+?^${}()|[\]\\]/g, "\\$&").replace(/\s+/g, "\\s+"));
  const sounds = ["ultra", "altron", "alteron", "electron", "ultran", "ultron"]; // common mishearings of "Ultron"
  if (words.some((w) => w.includes("ultron"))) words.push(...sounds);
  return new RegExp(`\\b(?:${[...new Set(words)].join("|")})\\b[\\s,.!?]*`, "i");
}

// ---------------- theme ----------------
let accentRGB = [0, 224, 255], accent2RGB = [122, 92, 255];
function applyTheme() {
  const [a, b] = ACCENTS[prefs.accent] || ACCENTS.cyan;
  document.documentElement.style.setProperty("--a", a);
  document.documentElement.style.setProperty("--a2", b);
  accentRGB = a.split(" ").map(Number); accent2RGB = b.split(" ").map(Number);
  document.body.classList.toggle("calm", prefs.calm);
  document.body.classList.toggle("no-chips", !prefs.chips);
  $("brainLabel").textContent = prefs.brain.toUpperCase();
  wakeOrb();
}

// ---------------- reactor (canvas) ----------------
const R = { state: "idle", level: 0.15, pulse: 0, t: 0 };
const cv = $("reactor"), cx = cv.getContext("2d");
const NPTS = NATIVE || /Android|iPhone/i.test(navigator.userAgent) ? 200 : 300;
const PTS = Array.from({ length: NPTS }, (_, i) => {
  const y = 1 - (i / (NPTS - 1)) * 2, r = Math.sqrt(1 - y * y), th = Math.PI * (3 - Math.sqrt(5)) * i;
  return [Math.cos(th) * r, y, Math.sin(th) * r, Math.random() * 6.28];
});
function setState(s, label, caption) {
  if (s !== R.state) wakeOrb();
  R.state = s;
  $("stateLabel").textContent = label;
  if (caption !== undefined) { $("caption").textContent = caption; $("caption").classList.toggle("dim", s === "idle"); }
  $("micBtn").classList.toggle("live", s === "listening");
}
// The orb draws 24 times a second while talking and 12 while asleep, and holds still when nobody is looking at it:
// 20 s after the last touch or change, behind settings, when Ultron is off, or in the background.
// The wait between frames is a timer, so the phone isn't woken for every screen refresh (60-120 a second).
const ORB_REST_MS = 20000;
let orbMoved = performance.now(), orbTimer = 0;
const orbResting = (now) => document.hidden || !$("sheet").hidden || document.body.classList.contains("killed")
  || (R.state === "idle" && now - orbMoved > ORB_REST_MS);
function orbNext(ms) { clearTimeout(orbTimer); orbTimer = setTimeout(() => requestAnimationFrame(draw), ms); }
function wakeOrb() { orbMoved = performance.now(); orbNext(0); }
addEventListener("pointerdown", wakeOrb, { passive: true });
function draw(now) {
  if (orbResting(now)) { clearTimeout(orbTimer); orbTimer = setTimeout(() => draw(performance.now()), 1000); return; }
  const idle = R.state === "idle" || prefs.calm;
  orbNext(idle ? 75 : 34);
  const dpr = Math.min(devicePixelRatio || 1, NATIVE ? 1.25 : 1.5);
  const w = cv.clientWidth, h = cv.clientHeight;
  if (cv.width !== Math.round(w * dpr)) { cv.width = Math.round(w * dpr); cv.height = Math.round(h * dpr); }
  cx.setTransform(dpr, 0, 0, dpr, 0, 0);
  cx.clearRect(0, 0, w, h);
  const calm = prefs.calm;
  const dt = calm ? 0.4 : 1;
  R.t += (idle ? 0.05 : 0.033) * dt;
  const target = { idle: 0.16 + 0.04 * Math.sin(R.t * 1.4), listening: 0.62 + Math.random() * 0.25, thinking: 0.48,
    speaking: 0.4 + R.pulse * 0.5, awake: 0.3 + 0.06 * Math.sin(R.t * 3) }[R.state] ?? 0.2;
  R.level += (target - R.level) * 0.08;
  R.pulse *= 0.9;
  const [r, g, b] = accentRGB, [r2, g2, b2] = accent2RGB;
  const c = (a) => `rgba(${r},${g},${b},${a})`, c2 = (a) => `rgba(${r2},${g2},${b2},${a})`;
  const X = w / 2, Y = h / 2, base = Math.min(w, h) * 0.26, L = R.level;

  // halo
  const halo = cx.createRadialGradient(X, Y, base * 0.2, X, Y, base * 2.1);
  halo.addColorStop(0, c(0.28 + L * 0.25)); halo.addColorStop(0.45, c(0.07 + L * 0.06)); halo.addColorStop(1, c(0));
  cx.fillStyle = halo; cx.fillRect(0, 0, w, h);

  // rings
  const spin = R.state === "thinking" ? 3 : 1;
  const rings = [[1.42, 0.55, 3, 1.2], [1.62, -0.35, 5, 0.9], [1.82, 0.22, 2, 0.6]];
  rings.forEach(([k, sp, segs, alpha], idx) => {
    const rad = base * (k + L * 0.06);
    const rot = R.t * sp * spin;
    cx.lineWidth = idx === 0 ? 2 : 1.2;
    for (let s = 0; s < segs; s++) {
      const a0 = rot + (s * Math.PI * 2) / segs, a1 = a0 + (Math.PI * 2) / segs * 0.62;
      // glow without shadowBlur (cheap): a wide faint stroke under a thin bright one
      cx.lineWidth = (idx === 0 ? 2 : 1.2) + 5;
      cx.strokeStyle = idx === 1 ? c2(0.07 + L * 0.05) : c(0.08 + L * 0.08);
      cx.beginPath(); cx.arc(X, Y, rad, a0, a1); cx.stroke();
      cx.lineWidth = idx === 0 ? 2 : 1.2;
      cx.strokeStyle = idx === 1 ? c2(0.35 * alpha + L * 0.2) : c(0.35 * alpha + L * 0.3);
      cx.beginPath(); cx.arc(X, Y, rad, a0, a1); cx.stroke();
    }
  });
  // tick ring
  const ticks = 72, tr = base * 2.0;
  for (let i = 0; i < ticks; i++) {
    const a = (i / ticks) * Math.PI * 2 - R.t * 0.15;
    const on = (i + Math.floor(R.t * 6)) % 9 === 0;
    const len = on ? 7 : 3;
    cx.strokeStyle = c(on ? 0.6 : 0.16); cx.lineWidth = 1;
    cx.beginPath();
    cx.moveTo(X + Math.cos(a) * tr, Y + Math.sin(a) * tr);
    cx.lineTo(X + Math.cos(a) * (tr + len), Y + Math.sin(a) * (tr + len)); cx.stroke();
  }

  // particle sphere
  const rotY = R.t * (0.35 + L * 0.9), rotX = 0.42 + Math.sin(R.t * 0.3) * 0.12;
  const cy = Math.cos(rotY), sy = Math.sin(rotY), cxr = Math.cos(rotX), sxr = Math.sin(rotX);
  for (const [px, py, pz, ph] of PTS) {
    const wob = 1 + L * 0.22 * Math.sin(R.t * 4 + ph * 3) + (R.state === "speaking" ? R.pulse * 0.12 * Math.sin(ph * 7 + R.t * 9) : 0);
    let x = px * cy + pz * sy, z = -px * sy + pz * cy;
    let y = py * cxr - z * sxr; z = py * sxr + z * cxr;
    const persp = 1 / (1.9 - z * 0.6);
    const sx = X + x * base * wob * persp * 1.5, syy = Y + y * base * wob * persp * 1.5;
    const depth = (z + 1) / 2;
    cx.fillStyle = depth > 0.55 ? c(0.25 + depth * 0.75) : c2(0.12 + depth * 0.4);
    const size = 0.6 + depth * 1.6 + L * 0.6;
    cx.fillRect(sx - size / 2, syy - size / 2, size, size);
  }
  // core
  const core = cx.createRadialGradient(X, Y, 0, X, Y, base * (0.55 + L * 0.2));
  core.addColorStop(0, `rgba(255,255,255,${0.75 + L * 0.2})`); core.addColorStop(0.25, c(0.65)); core.addColorStop(1, c(0));
  cx.fillStyle = core; cx.beginPath(); cx.arc(X, Y, base * (0.6 + L * 0.25), 0, Math.PI * 2); cx.fill();
}
wakeOrb();

// ---------------- clock ----------------
function tick() {
  const d = new Date();
  $("clock").textContent = d.toLocaleTimeString("en-IN", { hour: "2-digit", minute: "2-digit" });
  $("date").textContent = d.toLocaleDateString("en-IN", { weekday: "short", day: "numeric", month: "short" });
}
tick(); setInterval(tick, 15000);

// ---------------- feed ----------------
function add(role, text, { err = false, meta = "", animate = false } = {}) {
  document.body.classList.add("chatting");
  const div = document.createElement("div");
  div.className = `msg ${role}${err ? " err" : ""}`;
  $("feed").appendChild(div);
  const finish = () => {
    div.innerHTML = linkify(text) + (meta ? `<span class="meta">${esc(meta)}</span>` : "");
    $("feed").scrollTop = $("feed").scrollHeight;
  };
  if (animate && !prefs.calm && text.length < 900) {
    let i = 0;
    const step = () => {
      i = Math.min(text.length, i + Math.max(2, Math.round(text.length / 60)));
      div.textContent = text.slice(0, i);
      $("feed").scrollTop = $("feed").scrollHeight;
      if (i < text.length) requestAnimationFrame(step); else finish();
    };
    step();
  } else finish();
  return div;
}
function typing(on) {
  $("typing")?.remove();
  if (!on) return;
  const d = document.createElement("div");
  d.id = "typing"; d.className = "msg model typing"; d.innerHTML = "<i></i><i></i><i></i>";
  $("feed").appendChild(d); $("feed").scrollTop = $("feed").scrollHeight;
}
function addAction(url) {
  const b = document.createElement("button");
  b.className = "action";
  const label = url.startsWith("tel:") ? `<b>☎</b> Call ${esc(url.slice(4))}` : url.includes("wa.me") ? "<b>✆</b> Open WhatsApp"
    : url.includes("youtube") ? "<b>▶</b> Play on YouTube" : `<b>↗</b> ${esc(new URL(url).hostname)}`;
  b.innerHTML = label;
  b.onclick = () => openUrl(url, true);
  $("feed").appendChild(b); $("feed").scrollTop = $("feed").scrollHeight;
}
// A message he can edit and copy. He pastes and sends it himself.
function showDraft(d) {
  const box = document.createElement("div"); box.className = "msg model draft";
  const t = document.createElement("textarea"); t.value = d.text || ""; t.rows = 7; t.setAttribute("aria-label", `Message${d.name ? ` to ${d.name}` : ""}`);
  const copy = document.createElement("button"); copy.className = "btn primary sm"; copy.textContent = "Copy message";
  copy.onclick = async () => {
    let ok = false;
    try { await navigator.clipboard.writeText(t.value); ok = true; } catch { t.focus(); t.select(); try { ok = document.execCommand("copy"); } catch { /* below */ } }
    toast(ok ? "Copied. Paste it in LinkedIn and send it yourself." : "Couldn't copy. Press and hold the text to copy it.");
  };
  box.append(t, copy);
  if (d.name) {
    const sent = document.createElement("button"); sent.className = "btn ghost sm"; sent.textContent = "I sent it";
    sent.onclick = async () => {
      sent.disabled = true;
      try { const r = await api("/api/tool", { name: "client_leads", args: { action: "update", name: d.name, status: "contacted" } }); toast(String(r.result)); }
      catch (e) { sent.disabled = false; toast(e.message); }
    };
    box.append(sent);
  }
  $("feed").appendChild(box); $("feed").scrollTop = $("feed").scrollHeight;
}
// ---------------- "what's this song?" ----------------
const SONG_RE = /\b(what('?s| is) (this|that|the) song|which song is (this|playing)|(identify|recogni[sz]e|find|search|play) (this|the|that) song|name (of )?(this|that) song|song (ka )?naam|ye (kaun ?sa|konsa) (gaana|song))\b/i;
let lastSong = null; // { video, at } or { miss: true, at }

function wavFromFloat(samples, rate) {
  const buf = new ArrayBuffer(44 + samples.length * 2), v = new DataView(buf);
  const w = (o, t) => [...t].forEach((c, i) => v.setUint8(o + i, c.charCodeAt(0)));
  w(0, "RIFF"); v.setUint32(4, 36 + samples.length * 2, true); w(8, "WAVE"); w(12, "fmt ");
  v.setUint32(16, 16, true); v.setUint16(20, 1, true); v.setUint16(22, 1, true); v.setUint32(24, rate, true);
  v.setUint32(28, rate * 2, true); v.setUint16(32, 2, true); v.setUint16(34, 16, true); w(36, "data"); v.setUint32(40, samples.length * 2, true);
  samples.forEach((x, i) => v.setInt16(44 + i * 2, Math.max(-1, Math.min(1, x)) * 0x7fff, true));
  let bin = ""; const bytes = new Uint8Array(buf);
  for (let i = 0; i < bytes.length; i += 0x8000) bin += String.fromCharCode(...bytes.subarray(i, i + 0x8000));
  return btoa(bin);
}

function recordClip(seconds) {
  if (NATIVE) {
    return new Promise((res) => {
      const t = setTimeout(() => { window.__ultronClip = null; res(""); }, (seconds + 8) * 1000);
      window.__ultronClip = (b64) => { clearTimeout(t); window.__ultronClip = null; res(b64 || ""); };
      NATIVE.recordClip(seconds);
    });
  }
  return navigator.mediaDevices.getUserMedia({ audio: { echoCancellation: false, noiseSuppression: false, autoGainControl: true } }).then((stream) =>
    new Promise((res) => {
      const rec = new MediaRecorder(stream); const parts = [];
      rec.ondataavailable = (e) => parts.push(e.data);
      rec.onstop = async () => {
        stream.getTracks().forEach((t) => t.stop());
        try {
          const raw = await audioCtx().decodeAudioData(await new Blob(parts).arrayBuffer());
          const off = new OfflineAudioContext(1, Math.ceil(raw.duration * 16000), 16000);
          const src = off.createBufferSource(); src.buffer = raw; src.connect(off.destination); src.start();
          res(wavFromFloat((await off.startRendering()).getChannelData(0), 16000));
        } catch { res(""); }
      };
      rec.start(); setTimeout(() => rec.stop(), seconds * 1000);
    })).catch(() => "");
}

async function songFlow() {
  if (busy) return;
  busy = true; stopListening(); stopSpeaking();
  NATIVE?.keepOn?.(true); if (awake()) touch();
  const secs = 10; const end = Date.now() + secs * 1000;
  setState("listening", "LISTENING TO MUSIC", "Hold the phone towards the music…");
  const tick = setInterval(() => { $("stateLabel").textContent = `LISTENING TO MUSIC · ${Math.max(0, Math.ceil((end - Date.now()) / 1000))}s`; R.pulse = 0.6 + Math.random() * 0.4; }, 250);
  logEvent("song: recording");
  const audio = await recordClip(secs);
  clearInterval(tick);
  let reply;
  if (!audio) reply = "I couldn't use the microphone to listen to the song.";
  else {
    setState("thinking", "IDENTIFYING", "Recognising the song…"); typing(true);
    try {
      const out = await api("/api/song", { audio });
      typing(false);
      if (out.found) {
        const confident = out.title && out.confidence >= 0.45;
        const name = confident ? `"${out.title}"${out.artist ? ` by ${out.artist}` : ""}` : `"${out.video?.title}"`;
        reply = `${confident ? "That's" : "I think it's"} ${name}. Should I play it?`;
        lastSong = { video: out.video, query: confident ? `${out.title} ${out.artist}` : out.video?.title, at: Date.now() };
      } else {
        reply = "I couldn't recognise that song. Should I open Google's song search? You can hum it there too.";
        lastSong = { miss: true, at: Date.now() };
      }
      logEvent(`song: ${out.found ? out.title || out.video?.title : "not found"}${out.error ? ` (${out.error})` : ""}`);
    } catch (e) { typing(false); reply = e.message; }
  }
  store.history = [...store.history, { role: "user", text: "What's this song?" }, { role: "model", text: reply }];
  add("model", reply, { animate: true });
  if (lastSong?.video) addAction(lastSong.video.url);
  busy = false;
  await say(reply);
  if (awake()) { touch(); if (NATIVE) listenSoon(); }
}

// ---------------- camera vision ----------------
async function lookFlow(question) {
  if (busy) return;
  busy = true; stopListening(); stopSpeaking(); NATIVE?.keepOn?.(true); if (awake()) touch();
  const box = $("cam"), video = $("camVideo");
  let stream = null, reply;
  try {
    stream = await navigator.mediaDevices.getUserMedia({ video: { facingMode: { ideal: "environment" }, width: { ideal: 960 } }, audio: false });
    video.srcObject = stream; box.hidden = false; await video.play();
    for (let i = 3; i > 0; i--) { $("camCount").textContent = i; setState("listening", "LOOKING", "Hold steady…"); await new Promise((z) => setTimeout(z, 800)); }
    $("camCount").textContent = "";
    const w = Math.min(1024, video.videoWidth || 1024), h = Math.round(w * ((video.videoHeight || 768) / (video.videoWidth || 1024)));
    const c = document.createElement("canvas"); c.width = w; c.height = h; c.getContext("2d").drawImage(video, 0, 0, w, h);
    const image = c.toDataURL("image/jpeg", 0.72).split(",")[1];
    box.classList.add("snap");
    setState("thinking", "ANALYSING", question || "What is this?"); typing(true);
    const out = await api("/api/vision", { image, question, lang: prefs.lang === "hindi" ? "hindi" : "english" });
    reply = out.reply || "I couldn't make that out.";
  } catch (e) {
    reply = /Permission|NotAllowed/i.test(e.name + e.message) ? "I need camera permission. Allow the camera for Ultron and ask again." : (e.message || "The camera didn't open.");
  } finally {
    typing(false); stream?.getTracks().forEach((t) => t.stop()); video.srcObject = null;
    box.hidden = true; box.classList.remove("snap");
  }
  store.history = [...store.history, { role: "user", text: question || "What is this?" }, { role: "model", text: reply }];
  add("model", reply, { animate: true }); logEvent(`vision: ${reply.slice(0, 50)}`);
  busy = false;
  await say(reply);
  if (awake()) { touch(); if (NATIVE) listenSoon(); }
}
$("camClose")?.addEventListener("click", () => { $("cam").hidden = true; });


// ---------------- kill switch ----------------
const isKilled = () => (NATIVE?.killed ? Boolean(NATIVE.killed()) : Boolean(prefs.killed));
function applyKilled(off) {
  document.body.classList.toggle("killed", off);
  $("killBtn")?.setAttribute("aria-label", off ? "Turn Ultron on" : "Turn Ultron off");
  if (off) {
    stopLive(true); stopSpeaking(); stopListening(); clearTimeout(listenTimer);
    if (awakeUntil) sleepSession(true);
    busy = false; typing(false); setState("idle", "OFF", "Ultron is off");
  } else { setState("idle", "STANDBY", ""); idleState(); }
}
function setKilled(off) {
  prefs.killed = off; savePrefs();
  NATIVE?.kill?.(off);
  applyKilled(off); buzz(off ? 40 : 15); toast(off ? "Ultron is OFF — not listening, not replying" : "Ultron is ON");
  if (NATIVE) setTimeout(() => helperNote(off), 1200);
}
// Payment apps may refuse to work while an accessibility helper is enabled, so OFF also switches ours off in Android.
// Android never lets an app switch it back on: after paying, he does that himself.
function helperNote(off) {
  const s = nativeStatus(); if (!s || isKilled() !== off) return;
  if (off && s.accessOn) toast("The Screen and typing helper is still on. Switch it off in phone Settings, Accessibility, before paying.");
  else if (!off && s.accessOffByUltron && !s.accessOn) toast("Ultron is ON. The Screen and typing helper is still off: settings, Control Center, Fix.");
  renderNative();
}
$("killBtn")?.addEventListener("click", () => setKilled(!isKilled()));
window.__ultronPower = (off) => { prefs.killed = off; savePrefs(); applyKilled(off); };
document.addEventListener("visibilitychange", () => { if (!document.hidden && NATIVE?.killed) applyKilled(isKilled()); });

// ---------------- Live voice (real-time, human-like) ----------------
const live = { on: false, ws: null, mic: null, pctx: null, out: null, srcs: [], next: 0, said: "", reply: "", userEl: null, botEl: null, last: 0, pending: [], tried: [], running: new Map(), session: 0, handle: "", model: "", resumes: [], resuming: false, opening: null, early: [] };
const MIC_WORKLET = `class P extends AudioWorkletProcessor{constructor(){super();this.b=[];this.n=0}process(i){const c=i[0]&&i[0][0];if(c){this.b.push(new Float32Array(c));this.n+=c.length;if(this.n>=1280){const o=new Float32Array(this.n);let k=0;for(const x of this.b){o.set(x,k);k+=x.length}this.port.postMessage(o,[o.buffer]);this.b=[];this.n=0}}return true}}registerProcessor('ultron-mic',P)`;
const b64of = (buf) => { const u = new Uint8Array(buf); let s = ""; for (let i = 0; i < u.length; i += 0x8000) s += String.fromCharCode.apply(null, u.subarray(i, i + 0x8000)); return btoa(s); };
const liveWanted = () => prefs.liveMode && "WebSocket" in window && navigator.mediaDevices?.getUserMedia && window.AudioWorkletNode;

async function startLive() {
  if (live.on || isKilled()) return false;
  live.on = true; live.tried = []; live.resumes = []; live.running.clear(); live.pending = []; live.early = []; live.handle = ""; live.last = Date.now();
  document.body.classList.add("live");
  NATIVE?.liveMode?.(true); NATIVE?.keepOn?.(true);
  wakeSession(); setState("thinking", "CONNECTING", "Live voice…");
  try {
    await Promise.all([liveMic(), liveConnect()]); // together: what he says meanwhile is kept and sent once connected
    chime("wake"); buzz(15);
    setState("listening", "LIVE", "Talk naturally — I'm listening");
    logEvent("live: connected");
    return true;
  } catch (e) {
    logEvent(`live failed: ${String(e.message).slice(0, 80)}`);
    stopLive(true);
    return false;
  }
}

// Opens one connection. live.ws only changes once Gemini says it is ready, so a reconnect never drops a working one.
function liveOpen(cfg, model, handle = "") {
  return new Promise((res) => {
    const ws = new WebSocket(`wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1alpha.GenerativeService.BidiGenerateContentConstrained?access_token=${encodeURIComponent(cfg.token)}`);
    let settled = false;
    live.opening = ws;
    const done = (ok) => { settled = true; clearTimeout(t); if (live.opening === ws) live.opening = null; if (!ok) { try { ws.close(); } catch { /* closed */ } } res(ok); };
    const t = setTimeout(() => { if (!settled) done(false); }, 8000);
    // The 2.5 voice waits for every tool unless told not to; newer ones already carry on talking.
    const tools = /2\.5.*native-audio/.test(model) ? cfg.tools.map((x) => (x.name === "confirm_pending" ? x : { ...x, behavior: "NON_BLOCKING" })) : cfg.tools;
    ws.onopen = () => ws.send(JSON.stringify({ setup: {
      model: `models/${model}`,
      generationConfig: { responseModalities: ["AUDIO"], speechConfig: { voiceConfig: { prebuiltVoiceConfig: { voiceName: cfg.voice || "Charon" } } } },
      systemInstruction: { parts: [{ text: cfg.system }] },
      tools: [{ functionDeclarations: tools }],
      inputAudioTranscription: {}, outputAudioTranscription: {},
      realtimeInputConfig: { automaticActivityDetection: { silenceDurationMs: 500 } }, // answers sooner after he stops (default about 800)
      contextWindowCompression: { slidingWindow: {} },   // no 15-minute limit
      sessionResumption: handle ? { handle } : {},       // carry on after Google's connection limit
    } }));
    ws.onmessage = async (ev) => {
      let msg; try { msg = JSON.parse(typeof ev.data === "string" ? ev.data : await ev.data.text()); } catch { return; }
      if (msg.setupComplete && !settled) {
        if (!live.on) { done(false); return; } // he stopped while it was connecting
        const old = live.ws; live.ws = ws; done(true);
        if (old) { try { old.close(); } catch { /* closed */ } }
        return;
      }
      if (live.ws === ws) liveMessage(msg);
    };
    ws.onclose = (e) => {
      if (!settled) { logEvent(`live ${model}: closed ${e.code} ${String(e.reason).slice(0, 60)}`); done(false); return; }
      if (live.ws === ws && live.on) { logEvent(`live dropped ${e.code}`); live.ws = null; liveResume(); }
    };
  });
}
const liveConfig = (skip) => api("/api/live", { prefs: { style: prefs.style, lang: prefs.lang, brain: prefs.brain, title: prefs.title, liveVoice: prefs.liveVoice }, skip });

async function liveConnect() {
  for (let attempt = 0; attempt < 4 && live.on; attempt++) {
    const cfg = await liveConfig(live.tried);
    if (cfg.error) throw new Error(cfg.error);
    const model = (cfg.models || [])[0];
    if (!model) break;
    live.tried.push(model);
    live.handle = "";
    if (await liveOpen(cfg, model)) { live.model = model; live.session++; diag.model = `${model} (live)`; return; }
  }
  throw new Error("Live voice couldn't connect");
}

// Google closes long connections, and mobile networks drop. Carry on the same conversation; if that isn't possible, start a new one.
async function liveResume() {
  if (!live.on || live.resuming) return;
  live.resuming = true;
  const now = Date.now();
  live.resumes = live.resumes.filter((t) => now - t < 120000); live.resumes.push(now);
  try {
    if (live.resumes.length > 3) throw new Error("connection keeps dropping");
    let ok = false;
    if (live.handle) { const cfg = await liveConfig([]); ok = !cfg.error && live.on && await liveOpen(cfg, live.model, live.handle); }
    if (!ok && live.on) { live.tried = []; await liveConnect(); }
    logEvent(ok ? "live: carried on" : "live: new session");
  } catch (e) {
    logEvent(`live ended: ${String(e.message).slice(0, 60)}`);
    if (live.on && live.ws?.readyState !== 1) { toast("Live voice stopped. Tap the orb to start again."); stopLive(); }
  } finally { live.resuming = false; }
}

async function liveMic() {
  const stream = await navigator.mediaDevices.getUserMedia({ audio: { echoCancellation: true, noiseSuppression: true, autoGainControl: true, channelCount: 1 } });
  const ctx = new AudioContext({ sampleRate: 16000 });
  await ctx.audioWorklet.addModule(URL.createObjectURL(new Blob([MIC_WORKLET], { type: "text/javascript" })));
  const src = ctx.createMediaStreamSource(stream), node = new AudioWorkletNode(ctx, "ultron-mic");
  node.port.onmessage = (e) => {
    const f = e.data, ws = live.ws;
    const i16 = new Int16Array(f.length);
    for (let i = 0; i < f.length; i++) i16[i] = Math.max(-1, Math.min(1, f[i])) * 0x7fff;
    // Only words (liveMessage) keep the conversation open. Loudness used to, so a fan or traffic held the mic, screen and network on.
    const piece = JSON.stringify({ realtimeInput: { audio: { data: b64of(i16.buffer), mimeType: "audio/pcm;rate=16000" } } });
    if (ws && ws.readyState === 1) { for (const p of live.early.splice(0)) ws.send(p); ws.send(piece); }
    else { live.early.push(piece); if (live.early.length > 75) live.early.shift(); } // at most the last 6 s
  };
  src.connect(node);
  live.mic = { stream, ctx };
  if (!live.on) { stream.getTracks().forEach((t) => t.stop()); ctx.close().catch(() => {}); live.mic = null; } // the connection failed meanwhile
}

function livePlay(b64) {
  const ctx = live.pctx ||= new AudioContext({ sampleRate: 24000 });
  if (ctx.state === "suspended") ctx.resume().catch(() => {});
  if (!live.out) { live.out = ctx.createGain(); live.out.gain.value = 1.1; live.out.connect(ctx.destination); }
  const bin = atob(b64), n = bin.length >> 1, f = new Float32Array(n);
  for (let i = 0; i < n; i++) { let v = bin.charCodeAt(2 * i) | (bin.charCodeAt(2 * i + 1) << 8); if (v >= 32768) v -= 65536; f[i] = v / 32768; }
  const buf = ctx.createBuffer(1, n, 24000); buf.copyToChannel(f, 0);
  const s = ctx.createBufferSource(); s.buffer = buf; s.connect(live.out);
  const at = Math.max(ctx.currentTime + 0.03, live.next); s.start(at); live.next = at + buf.duration;
  live.srcs.push(s); live.last = Date.now(); if (awake()) touch();
  if (R.state !== "speaking") setState("speaking", "LIVE");
  s.onended = () => { live.srcs = live.srcs.filter((x) => x !== s); if (!live.srcs.length && live.on) setState("listening", "LIVE", live.said || "Listening…"); };
}
function liveHush() { for (const s of live.srcs) { try { s.stop(); } catch { /* ended */ } } live.srcs = []; live.next = 0; }

function liveBubble(role, text) {
  const key = role === "user" ? "userEl" : "botEl";
  if (!live[key]) { add(role, ""); live[key] = $("feed").lastElementChild; }
  live[key].textContent = text; $("feed").scrollTop = $("feed").scrollHeight;
}

function liveMessage(msg) {
  const sc = msg.serverContent;
  if (sc) {
    if (sc.interrupted) { liveHush(); logEvent("live: you cut in"); }
    if (sc.inputTranscription?.text) { live.said += sc.inputTranscription.text; liveBubble("user", live.said.trim()); live.last = Date.now(); }
    if (sc.outputTranscription?.text) { live.reply += sc.outputTranscription.text; liveBubble("model", live.reply.trim()); }
    for (const p of sc.modelTurn?.parts || []) if (p.inlineData?.data && /audio/.test(p.inlineData.mimeType || "audio")) livePlay(p.inlineData.data);
    if (sc.turnComplete || sc.interrupted) {
      if (live.said.trim() || live.reply.trim()) {
        store.history = [...store.history, { role: "user", text: live.said.trim() || "…" }, { role: "model", text: live.reply.trim() || "…" }];
        if (live.said.trim()) saidSinceLearn++;
      }
      live.said = ""; live.reply = ""; live.userEl = null; live.botEl = null;
      if (awake()) touch();
    }
  }
  if (msg.toolCall?.functionCalls?.length) liveTools(msg.toolCall.functionCalls);
  for (const id of msg.toolCallCancellation?.ids || []) live.running.delete(id);
  if (msg.sessionResumptionUpdate?.resumable && msg.sessionResumptionUpdate.newHandle) live.handle = msg.sessionResumptionUpdate.newHandle;
  if (msg.goAway) { logEvent("live: connection limit, reconnecting"); liveResume(); }
}

function livePhone(name) {
  if (!NATIVE) return null;
  const phone = { app: true };
  if (name === "phone_notifications" || name === "reply_message") { try { phone.notifications = JSON.parse(NATIVE.notifications(1440)); } catch { phone.notifications = null; } }
  if ((name === "my_location" || name === "find_nearby") && NATIVE.location) {
    const raw = String(NATIVE.location() || "");
    phone.location = raw.startsWith("!") ? { error: raw.slice(1) } : (() => { try { return JSON.parse(raw); } catch { return { error: "nofix" }; } })();
  }
  return phone;
}

// Several tasks at once: every tool runs on its own and answers as soon as it is ready, while the conversation goes on.
function liveTools(calls) { return Promise.all(calls.map(liveTool)); }
async function liveTool(fc) {
  const said = live.said, session = live.session;
  live.running.set(fc.id, fc.name); liveTasks();
  let result;
  try {
    if (fc.name === "confirm_pending") result = await liveApprove(Boolean(fc.args?.ok));
    else {
      const out = await api("/api/tool", { name: fc.name, args: fc.args || {}, said, phone: livePhone(fc.name) });
      result = out.result;
      if (live.on) {
        if (out.confirm) {
          live.pending.push(out.confirm); livePending();
          if (live.pending.length > 1) result = `${typeof result === "string" ? result : JSON.stringify(result)} (Another approval is waiting first: ${live.pending[0].summary}. Ask about that one before this.)`;
        }
        for (const a of out.actions || []) {
          // Gemini gets what really happened: dialled, not found, or several people to choose from.
          if (NATIVE && /^(call|whatsapp|sms)$/.test(a.native?.type)) result = livePhoneAction(a) || result;
          else liveAction(a);
        }
      }
    }
  } catch (e) { result = `Error: ${e.message}`; }
  const cancelled = !live.running.delete(fc.id); liveTasks();
  logEvent(`live tool: ${fc.name}${cancelled ? " (cancelled)" : ""}`);
  if (!live.on || cancelled) return;
  live.last = Date.now();
  if (session === live.session) liveSend({ toolResponse: { functionResponses: [{ id: fc.id, name: fc.name, response: { result } }] } });
  else liveTell(`(The ${fc.name} task you started earlier finished. Result: ${typeof result === "string" ? result : JSON.stringify(result)}. Tell him briefly.)`);
}
// A result that arrives during a reconnect waits for the new connection instead of getting lost.
function liveSend(obj) {
  if (live.ws?.readyState === 1) live.ws.send(JSON.stringify(obj));
  else if (live.on) setTimeout(() => liveSend(obj), 500);
}
const liveTell = (text) => liveSend({ clientContent: { turns: [{ role: "user", parts: [{ text }] }], turnComplete: true } });
function liveTasks() {
  const n = live.running.size;
  if (live.on && n && !live.srcs.length) setState("listening", "LIVE", n === 1 ? "Working on it, keep talking" : `Working on ${n} tasks, keep talking`);
}
// Approvals wait in line, so a "yes" can only ever answer the one on the card.
function livePending() {
  const p = live.pending[0];
  if (p) $("confirmText").textContent = p.summary;
  $("confirm").hidden = !p;
}
async function liveApprove(ok) {
  const p = live.pending.shift();
  if (!p) return "Nothing is waiting for approval.";
  livePending();
  const r = await api("/api/confirm", { id: p.id, ok });
  (r.actions || []).forEach(liveAction);
  const next = live.pending[0];
  return (typeof r.reply === "string" ? r.reply : "Done.") + (next ? ` Next one waiting for his yes or no: ${next.summary}` : "");
}
function livePhoneAction(a) {
  const r = String(NATIVE.action(JSON.stringify(a.native)) || "");
  logEvent(`phone: ${r.slice(0, 50)}`);
  if (r.startsWith("?")) return `Not done yet. Ask him: ${r.slice(1)} Then use the same tool again with the name he picks.`;
  if (r.startsWith("!")) return `Not done: ${r.slice(1)}`;
  if (a.native.type === "call") { add("model", r); stopLive(true); } // the call needs the microphone and speaker now
  return r;
}
function liveAction(a) {
  // These need the microphone, camera or screen: leave live mode first, then hand over.
  if (a.agent || a.song || a.camera || a.translate || a.screen || a.endLive) { setTimeout(() => { stopLive(true); setTimeout(() => runAction(a), 400); }, 2500); return; }
  runAction({ ...a, leave: false });
}

// Approve / Cancel tapped on the card during a live conversation: tell Gemini what he chose.
async function liveCard(ok) {
  try { liveTell(`(He tapped ${ok ? "Approve" : "Cancel"} on the card. Result: ${await liveApprove(ok)} Tell him in a few words.)`); }
  catch (e) { toast(e.message); }
}
function stopLive(quiet = false) {
  if (!live.on && !live.ws && !live.mic) return;
  live.on = false;
  for (const w of [live.ws, live.opening]) { try { w?.close(); } catch { /* closed */ } }
  live.ws = null; live.opening = null; live.running.clear();
  if (live.pending.length) { live.pending = []; livePending(); }
  liveHush();
  live.pctx?.suspend?.().catch(() => {});
  if (live.mic) { live.mic.stream.getTracks().forEach((t) => t.stop()); live.mic.ctx.close().catch(() => {}); live.mic = null; }
  document.body.classList.remove("live");
  NATIVE?.liveMode?.(false);
  if (!quiet) { sleepSession(); }
}
setInterval(() => {
  if (!live.on) return;
  const idleFor = Date.now() - live.last;
  if (!live.srcs.length && !live.running.size && !live.resuming && idleFor > Math.max(60, Number(prefs.follow) || 60) * 1000) { logEvent("live: quiet for a minute"); stopLive(); }
}, 2000);

// ---------------- your screen ----------------
async function screenFlow(question, client = false) {
  if (busy) return;
  busy = true; if (awake()) touch();
  let reply, draft = null;
  try {
    const shot = JSON.parse(NATIVE?.screen?.() || '{"error":"app"}');
    if (shot.error === "off") reply = "To see your screen I need the Screen and typing helper. Open settings, Control Center, and tap Fix next to it, then switch Ultron on.";
    else if (shot.error === "private") reply = "That was a banking, payment or password screen, so I didn't look at it.";
    else if (shot.error) reply = "I didn't catch the screen. Open the app you want me to see, then say Ultron and ask again.";
    else {
      setState("thinking", "READING SCREEN", shot.app || ""); typing(true);
      const out = await api("/api/vision", { screen: { app: shot.app, text: shot.text }, image: shot.image || "", question, client, lang: prefs.lang === "hindi" ? "hindi" : "english" });
      reply = out.reply || "I couldn't make sense of that screen."; draft = out.draft || null;
    }
  } catch (e) { reply = e.message; }
  typing(false);
  store.history = [...store.history, { role: "user", text: question || "What's on my screen?" }, { role: "model", text: reply }];
  add("model", reply, { animate: true }); logEvent(`screen: ${reply.slice(0, 50)}`);
  if (draft) showDraft(draft);
  busy = false;
  await say(reply);
  if (awake()) { touch(); if (NATIVE) listenSoon(); }
}

// ---------------- live translator ----------------
const LOCALES = { en: "en-IN", hi: "hi-IN", mr: "mr-IN", gu: "gu-IN", ta: "ta-IN", te: "te-IN", kn: "kn-IN", ml: "ml-IN", bn: "bn-IN", ur: "ur-IN",
  es: "es-ES", fr: "fr-FR", de: "de-DE", ar: "ar-SA", ja: "ja-JP", zh: "zh-CN" };
const TVOICES = { hi: "hi-IN-MadhurNeural", mr: "mr-IN-ManoharNeural", gu: "gu-IN-NiranjanNeural", ta: "ta-IN-ValluvarNeural", te: "te-IN-MohanNeural",
  kn: "kn-IN-GaganNeural", ml: "ml-IN-MidhunNeural", bn: "bn-IN-BashkarNeural", ur: "ur-IN-SalmanNeural", es: "es-ES-AlvaroNeural", fr: "fr-FR-HenriNeural",
  de: "de-DE-ConradNeural", ar: "ar-SA-HamedNeural", ja: "ja-JP-KeitaNeural", zh: "zh-CN-YunxiNeural" };
let translator = null;
function startTranslator(t) {
  const a = LOCALES[t.a] ? t.a : "hi", b = LOCALES[t.b] ? t.b : "en";
  translator = { a, b, rec: a === "en" ? LOCALES[b] : LOCALES[a] };
  document.body.classList.add("translating");
  $("stateLabel").textContent = `TRANSLATOR · ${a.toUpperCase()} ⇄ ${b.toUpperCase()}`;
  logEvent(`translator: ${a} <-> ${b}`);
  if (awake()) touch();
  if (NATIVE) listenSoon();
}
function stopTranslator() {
  translator = null; document.body.classList.remove("translating"); logEvent("translator: off");
}
async function translateTurn(text) {
  if (/\b(stop|end|exit|band karo|ruko)\b.*(translat|anuvad)|^(stop|exit|band karo)$/i.test(text)) {
    stopTranslator(); add("user", text); const m = "Translator off."; add("model", m); await say(m);
    if (awake()) { touch(); if (NATIVE) listenSoon(); }
    return;
  }
  add("user", text); busy = true; stopListening(); if (awake()) touch();
  setState("thinking", "TRANSLATING", text);
  let out;
  try { out = await api("/api/translate", { text, from: translator.a, to: translator.b }); }
  catch (e) { out = { error: e.message }; }
  busy = false;
  if (out.error || !out.text) { add("model", out.error || "I couldn't translate that.", { err: true }); }
  else {
    add("model", out.text, { meta: `→ ${String(out.to).toUpperCase()}` });
    voiceOverride = TVOICES[out.to] || "";
    try { await say(out.text); } finally { voiceOverride = ""; }
  }
  if (translator && awake()) { touch(); if (NATIVE) listenSoon(); }
}

function playLastSong(text) {
  const s = lastSong; lastSong = null;
  if (s.miss) { runAction({ native: { type: "songsearch" } }); return true; }
  if (/spotify/i.test(text)) { runAction({ native: { type: "play", query: s.query, app: "spotify" } }); return true; }
  if (s.video) { openUrl(s.video.url, true); return true; }
  return false;
}

// Several people match a name: ask, remember the question, and keep listening for the answer.
async function askWho(question) {
  store.history = [...store.history, { role: "model", text: question }];
  add("model", question); wakeSession();
  await say(question);
  touch(); if (NATIVE) listenSoon();
}

function runAction(a) {
  if (a.song) return void songFlow();
  if (a.camera) return void lookFlow(a.question);
  if (a.screen) return void screenFlow(a.question, Boolean(a.client));
  if (a.draft) return showDraft(a.draft);
  if (a.agent) {
    const r = NATIVE?.agent ? String(NATIVE.agent(a.agent)) : "!app";
    if (r === "!off") { const m = "To use apps for you, switch on the Screen and typing helper: settings, Control Center, Fix."; add("model", m, { err: true }); say(m); }
    else if (r === "!app") toast("This works in the Ultron Android app");
    logEvent(`agent: ${a.agent.slice(0, 50)} → ${r}`);
    return;
  }
  if (a.translate) return void startTranslator(a.translate);
  if (a.native?.type === "reply") {
    if (!NATIVE?.replyNotification) return toast("Replying works in the Ultron Android app (v17+)");
    const r = String(NATIVE.replyNotification(a.native.app || "", a.native.to || "", a.native.text || ""));
    const bad = r.startsWith("!"), msg = bad ? r.slice(1) : r;
    logEvent(`reply: ${msg.slice(0, 60)}`);
    if (bad) { add("model", msg, { err: true }); say(msg); } else toast(`✓ ${msg}`); // success was already announced

    return;
  }
  if (a.app) {
    if (!NATIVE) return toast("Opening phone apps works in the Ultron Android app");
    const got = NATIVE.openApp(a.app);
    if (!got) { add("model", `I couldn't find an app called "${a.app}" on this phone.`, { err: true }); }
    return;
  }
  if (a.native) {
    if (NATIVE) {
      const r = String(NATIVE.action(JSON.stringify(a.native)) || ""), msg = r.replace(/^[!?]/, "");
      if (r.startsWith("!")) { add("model", msg, { err: true }); say(msg); }
      else if (r.startsWith("?")) askWho(msg);
      return r;
    }
    if (a.native.type === "navigate") return void openUrl(`https://www.google.com/maps/dir/?api=1&destination=${encodeURIComponent(a.native.place)}`, true);
    return toast("That works in the Ultron Android app");
  }
  if (a.open && !openUrl(a.open)) addAction(a.open);
}

function openUrl(url, fromTap = false) {
  if (NATIVE) { NATIVE.open(url); return true; }
  if (url.startsWith("tel:")) { location.href = url; return true; }
  const w = window.open(url, "_blank", "noopener");
  if (!w && fromTap) location.href = url;
  return Boolean(w);
}

// ---------------- speech out ----------------
let voices = [];
function loadVoices() {
  voices = (speechSynthesis.getVoices() || []).filter((v) => /^(en|hi)/i.test(v.lang));
  const sel = $("voiceSel");
  sel.innerHTML = `<option value="">Auto (best Indian English)</option>` +
    voices.map((v) => `<option value="${esc(v.voiceURI)}">${esc(v.name)} · ${esc(v.lang)}</option>`).join("");
  sel.value = prefs.voice;
}
function pickVoice() {
  if (prefs.voice) { const v = voices.find((x) => x.voiceURI === prefs.voice); if (v) return v; }
  const want = prefs.lang === "hindi" ? /hi-IN/i : /en-IN/i;
  return voices.find((v) => want.test(v.lang) && /male|ravi|hemant|prabhat/i.test(v.name)) || voices.find((v) => want.test(v.lang))
    || voices.find((v) => /en-GB/i.test(v.lang)) || voices[0] || null;
}
if ("speechSynthesis" in window) { loadVoices(); speechSynthesis.onvoiceschanged = loadVoices; }

let speaking = false, cloudSrc = null, cloudOsc = null, cloudFail = 0;

// ---- instant voice: greetings are pre-made in Ultron's voice and kept on the phone ----
const VOICE_CACHE = "ultron-voice-v1";
function greetLines() {
  const t = prefs.title || "Sir";
  return [`Yes ${t}?`, `At your service, ${t}.`, `I'm listening, ${t}.`, `Go ahead, ${t}.`];
}
const voiceKey = (text) => `/__voice/${voiceOverride || prefs.tVoice}/${prefs.depth}/${prefs.tRate}/${encodeURIComponent(text)}`;
let voiceOverride = "";
function ttsRequest(text, ms = 6000) {
  return fetch("/api/tts", {
    signal: AbortSignal.timeout(ms),
    method: "POST",
    headers: { "Content-Type": "application/json", "x-ultron-key": store.pw },
    body: JSON.stringify({ text, voice: voiceOverride || prefs.tVoice, pitch: voiceOverride ? -6 : Number(prefs.depth), rate: voiceOverride ? 0 : Number(prefs.tRate) }),
  });
}
async function prefetchVoice() {
  if (!prefs.cloudVoice || !store.pw || !("caches" in window) || !navigator.onLine) return;
  try {
    const c = await caches.open(VOICE_CACHE);
    for (const line of greetLines()) {
      if (await c.match(voiceKey(line))) continue;
      const r = await ttsRequest(line);
      if (r.ok) await c.put(voiceKey(line), r);
    }
  } catch { /* try again next time */ }
}
// Wake the servers while the user is still talking (they nap after a while unused).
let warmedAt = 0;
function warmVoice() {
  if (!prefs.cloudVoice || !navigator.onLine || Date.now() - warmedAt < 120000) return;
  warmedAt = Date.now(); fetch("/api/tts").catch(() => {});
}
function warmUp() {
  if (!store.pw || !navigator.onLine) return;
  fetch("/api/status", { headers: { "x-ultron-key": store.pw } }).catch(() => {});
  if (prefs.cloudVoice) fetch("/api/tts").catch(() => {});
}

function audioCtx() {
  actx ||= new (window.AudioContext || window.webkitAudioContext)();
  if (actx.state === "suspended") actx.resume().catch(() => {});
  restAudio();
  return actx;
}
// Phones only allow sound after a tap: unlock audio on the first touch anywhere.
addEventListener("pointerdown", () => audioCtx(), { once: true, capture: true });

function cleanSpeech(text) {
  return text.replace(/https?:\/\/\S+/g, "").replace(/[*_#`]/g, "").slice(0, 900);
}

// The laptop's Ultron voice (Microsoft neural voice from /api/tts) + the same metallic effect,
// built from Web Audio nodes: hollow comb ring, a slightly late second voice, low-end weight, faint ring-mod buzz.
// Reply -> short pieces: the first sentence is voiced (and starts playing) while the rest are still being made.
function speechParts(text) {
  const sents = text.match(/[^.!?।]+[.!?।]+["')\]]*\s*|[^.!?।]+$/g) || [text];
  const out = []; let cur = "";
  for (const raw of sents) {
    const t = raw.trim(); if (!t) continue;
    const limit = out.length === 0 ? 110 : 260; // tiny first piece = fast first word
    if (cur && (cur + " " + t).length > limit) { out.push(cur); cur = t; } else cur = cur ? `${cur} ${t}` : t;
    if (out.length === 0 && cur.length >= 40) { out.push(cur); cur = ""; }
  }
  if (cur) out.push(cur);
  return out.length ? out : [text];
}
async function voiceAudio(text, ms) {
  let r = null;
  try { r = "caches" in window ? await (await caches.open(VOICE_CACHE)).match(voiceKey(text)) : null; } catch { r = null; }
  if (!r) r = await ttsRequest(text, ms);
  if (!r.ok) throw new Error(`voice ${r.status}`);
  return r.arrayBuffer();
}
let sayGen = 0;
async function sayCloud(text) {
  const gen = ++sayGen;
  const ctx = audioCtx();
  if (ctx.state !== "running") { try { await Promise.race([ctx.resume(), new Promise((z) => setTimeout(z, 600))]); } catch { /* checked below */ } }
  if (ctx.state !== "running") throw new Error("audio blocked");
  const parts = speechParts(text);
  const jobs = [];
  const get = (i) => (jobs[i] ||= voiceAudio(parts[i], i === 0 ? 4000 : 6000).then((ab) => ctx.decodeAudioData(ab)));
  get(0); if (parts[1]) get(1);
  const t0 = performance.now();
  for (let i = 0; i < parts.length; i++) {
    let buf;
    try { buf = await get(i); }
    catch (e) {
      if (i === 0) throw e; // nothing said yet: phone voice says it all
      if (gen === sayGen) await sayDevice(parts.slice(i).join(" ")); // cloud stalled mid-reply: finish in the phone voice
      return;
    }
    if (gen !== sayGen) return; // stopped
    if (i === 0) logEvent(`voice: first words after ${Math.round(performance.now() - t0)} ms`);
    if (parts[i + 2]) get(i + 2); // stay two pieces ahead
    await playVoice(ctx, buf);
    if (gen !== sayGen) return;
  }
}
function playVoice(ctx, buf) {
  const k = Number(prefs.fx) || 0;
  const src = ctx.createBufferSource(); src.buffer = buf;
  const mix = ctx.createGain(); mix.gain.value = 1 / (1 + 0.75 * k);
  src.connect(mix);
  let osc = null;
  if (k > 0) {
    const comb = ctx.createDelay(0.05); comb.delayTime.value = 0.0085;
    const fb = ctx.createGain(); fb.gain.value = 0.5;
    const combOut = ctx.createGain(); combOut.gain.value = 0.32 * k;
    src.connect(comb); comb.connect(fb); fb.connect(comb); comb.connect(combOut); combOut.connect(mix);
    const late = ctx.createDelay(0.05); late.delayTime.value = 0.021;
    const lateOut = ctx.createGain(); lateOut.gain.value = 0.28 * k;
    src.connect(late); late.connect(lateOut); lateOut.connect(mix);
    const low = ctx.createBiquadFilter(); low.type = "lowpass"; low.frequency.value = 260;
    const lowOut = ctx.createGain(); lowOut.gain.value = 0.55 * k;
    src.connect(low); low.connect(lowOut); lowOut.connect(mix);
    const ring = ctx.createGain(); ring.gain.value = 0;
    osc = ctx.createOscillator(); osc.frequency.value = 46;
    const depthG = ctx.createGain(); depthG.gain.value = 0.12 * k;
    osc.connect(depthG); depthG.connect(ring.gain); src.connect(ring); ring.connect(mix); osc.start();
  }
  const comp = ctx.createDynamicsCompressor(); comp.threshold.value = -14; comp.ratio.value = 4;
  const boost = ctx.createGain(); boost.gain.value = 1.35;
  const an = ctx.createAnalyser(); an.fftSize = 512;
  mix.connect(comp); comp.connect(boost); boost.connect(an); an.connect(ctx.destination);
  const data = new Uint8Array(an.fftSize);
  return new Promise((done) => {
    cloudSrc = src; cloudOsc = osc;
    const meter = () => {
      if (cloudSrc !== src) return;
      an.getByteTimeDomainData(data);
      let sum = 0; for (const v of data) sum += (v - 128) ** 2;
      R.pulse = Math.max(R.pulse, Math.min(1, Math.sqrt(sum / data.length) / 28));
      requestAnimationFrame(meter);
    };
    let over = false;
    const end = () => { if (over) return; over = true; if (osc) try { osc.stop(); } catch { /* stopped */ } if (cloudSrc === src) cloudSrc = null; done(); };
    src.onended = end;
    setTimeout(end, buf.duration * 1000 + 2500); // safety: never stay stuck "speaking"
    src.start(); meter();
  });
}

function sayDevice(text) {
  const limit = 3000 + text.length * 110; // safety: never wait forever
  if (NATIVE) {
    return new Promise((done) => {
      let over = false;
      const end = () => { if (!over) { over = true; window.__ultronSpoken = null; done(); } };
      window.__ultronSpoken = end;
      const pump = setInterval(() => { if (over) clearInterval(pump); else R.pulse = Math.max(R.pulse, 0.35 + Math.random() * 0.5); }, 120);
      if (!NATIVE.speak(text)) { logEvent("voice: phone voice not ready"); end(); return; }
      logEvent("voice: phone voice");
      setTimeout(end, limit);
    });
  }
  return new Promise((resolve) => {
    let over = false;
    const done = () => { if (!over) { over = true; resolve(); } };
    setTimeout(done, limit);
    if (!("speechSynthesis" in window)) return done();
    speechSynthesis.cancel();
    const u = new SpeechSynthesisUtterance(text);
    const v = pickVoice(); if (v) { u.voice = v; u.lang = v.lang; }
    u.rate = Number(prefs.rate) || 1; u.pitch = Number(prefs.pitch) || 0.75;
    u.onboundary = () => { R.pulse = 1; };
    u.onend = done; u.onerror = done;
    speechSynthesis.speak(u);
    const pump = setInterval(() => { if (!speechSynthesis.speaking) clearInterval(pump); else R.pulse = Math.max(R.pulse, 0.35 + Math.random() * 0.5); }, 120);
  });
}

// ---- self-echo / double-answer protection ----
let lastSpoken = "", spokeEnd = 0, lastAsk = { text: "", at: 0 };
const words = (t) => String(t).toLowerCase().replace(/[^\p{L}\p{N} ]/gu, " ").split(/\s+/).filter((w) => w.length > 1);
function overlap(a, b) {
  const A = words(a), B = new Set(words(b)); if (!A.length || !B.size) return 0;
  return A.filter((w) => B.has(w)).length / A.length;
}
/** Why a heard sentence should be ignored: Ultron hearing itself, or the same sentence delivered twice. */
function rejectHeard(text) {
  if (speaking) return "while speaking";
  if (busy) return "while busy";
  const since = Date.now() - spokeEnd, n = words(text).length, o = overlap(text, lastSpoken);
  const answer = YES.test(text) || NO.test(text) || /^(play|send|open|call|stop|cancel|haan|nahi)\b/i.test(text);
  if (!answer && ((since < 3500 && n >= 4 && o >= 0.75) || (since < 9000 && n >= 6 && o >= 0.85))) return "echo"; // short replies like "yes, play it" always pass
  if (text.toLowerCase() === lastAsk.text && Date.now() - lastAsk.at < 6000) return "duplicate";
  return "";
}

function stopSpeaking() {
  sayGen++;
  NATIVE?.stopSpeak?.(); if (window.__ultronSpoken) window.__ultronSpoken();
  if (cloudSrc) { try { cloudSrc.stop(); } catch { /* ended */ } cloudSrc = null; }
  if ("speechSynthesis" in window) speechSynthesis.cancel();
}

async function say(text) {
  text = cleanSpeech(text || "");
  if (!prefs.speak || !text) return;
  stopListening(); stopSpeaking();
  speaking = true; setState("speaking", "SPEAKING"); lastSpoken = text;
  NATIVE?.speaking(true);
  try {
    if (prefs.cloudVoice && store.pw && cloudFail < 3) {
      try { await sayCloud(text); cloudFail = 0; logEvent("voice: Ultron cloud voice"); }
      catch (e) { cloudFail++; logEvent(`voice: cloud failed (${e.message})`); await sayDevice(text); }
    } else await sayDevice(text);
  } finally {
    speaking = false; spokeEnd = Date.now(); NATIVE?.speaking(false);
    if (awake()) touch();
    idleState(); resumeHandsFree();
  }
}
let nativeTurn = false;

// ---- conversation session: "Ultron" wakes it; it sleeps after 60 s with no speech from either side ----
const awake = () => Date.now() < awakeUntil;
function touch() { awakeUntil = Date.now() + Math.max(60, Number(prefs.follow) || 60) * 1000; }
function wakeSession() { const was = awake(); touch(); NATIVE?.keepOn?.(true); return was; }
let saidSinceLearn = 0;
function learnFromChat() {
  if (!prefs.learn || !store.pw || !navigator.onLine || saidSinceLearn < 2) return; // nothing much said
  const n = Math.min(16, saidSinceLearn * 2 + 2); saidSinceLearn = 0;
  api("/api/learn", { history: store.history.slice(-n) }).then((r) => { if (r?.added?.length) logEvent(`learned: ${r.added.join(" · ").slice(0, 80)}`); }).catch(() => {});
}
function sleepSession(silent = false) {
  if (translator) stopTranslator();
  if (awakeUntil) learnFromChat();
  if (live.on) { stopLive(true); }
  awakeUntil = 0; nativeTurn = false;
  NATIVE?.keepOn?.(false);
  if (!silent) chime("sleep");
  idleState();
}
setInterval(() => {
  if (document.hidden && !awakeUntil) return;
  if (awakeUntil && !awake() && !busy && !speaking) { sleepSession(); return; }
  if (awake() && (R.state === "listening" || R.state === "awake")) {
    const left = Math.ceil((awakeUntil - Date.now()) / 1000);
    $("stateLabel").textContent = `${R.state === "listening" ? "LISTENING" : "AWAKE"} · ${left}s`;
  }
}, 1000);

function idleState() {
  if (NATIVE && !busy && !speaking && !recActive && !awake()) NATIVE.idle(); // asleep: background wake word takes the mic
  const word = (prefs.wake.split(",")[0] || "Ultron").trim().replace(/^\w/, (c) => c.toUpperCase());
  if (awake()) setState("awake", "AWAKE", "Go ahead, I'm listening");
  else if (handsFree || (NATIVE && prefs.bgWake)) setState("idle", "SLEEPING", `Say "${word}" to wake me`);
  else setState("idle", "STANDBY", `Tap the core or say "${word}"`);
}

// ---------------- server ----------------
async function api(path, payload) {
  const r = await fetch(path, {
    method: payload ? "POST" : "GET",
    headers: { "Content-Type": "application/json", "x-ultron-key": store.pw },
    body: payload ? JSON.stringify(payload) : undefined,
  });
  const data = await r.json().catch(() => ({ error: `Server error ${r.status}` }));
  if (r.status === 401) throw Object.assign(new Error("Wrong app password — open Control Center › General."), { auth: true });
  if (!r.ok && data.error) throw new Error(data.error);
  return data;
}

const YES = /^(yes|yeah|yep|approve|approved|confirm|do it|go ahead|send it|post it|haan|ha|ok(ay)?)\b/i;
const NO = /^(no|nope|cancel|stop|don'?t|deny|nahi|mat)\b/i;
let busy = false, pending = null;

async function ask(text) {
  text = text.trim();
  if (!text || busy) return;
  if (!store.pw) { openSettings("general"); toast("Enter your app password first"); return; }
  if (translator) return translateTurn(text);
  if (SONG_RE.test(text)) { add("user", text); return songFlow(); }
  if (lastSong && Date.now() - lastSong.at < 120000 && /^(yes|yeah|yep|haan|ha|sure|ok(ay)?|play|chala|bajao)\b/i.test(text)) {
    add("user", text);
    const msg = lastSong.miss ? "Opening Google's song search." : "Playing it now.";
    add("model", msg); await say(msg); playLastSong(text);
    if (NATIVE) { sleepSession(true); NATIVE.idle(); }
    return;
  }
  if (isKilled()) { toast("Ultron is off — tap ⏻ to turn it on"); return; }
  lastAsk = { text: text.toLowerCase(), at: Date.now() }; saidSinceLearn++;
  if (pending && prefs.voiceConfirm && YES.test(text)) return decide(true);
  if (pending && NO.test(text)) return decide(false);
  if (pending) decide(false, true);
  add("user", text);
  $("input").value = "";
  if (awake()) touch();
  busy = true; stopListening();
  warmVoice(); // the voice server wakes while Gemini thinks
  setState("thinking", "PROCESSING", text); typing(true); buzz(8);
  const history = store.history.slice(-(Number(prefs.context) || 12));
  try {
    // Phone notifications go to Ultron only when the request is about messages or updates.
    let phone = NATIVE ? { app: true } : null;
    if (NATIVE && /\b(notif|whats ?app|message|msg|chat|dm|insta|instagram|youtube|update|new|brief|missed|reply|replied|anyone|anything)/i.test(text)) {
      let list = null; try { list = JSON.parse(NATIVE.notifications(1440)); } catch { list = null; }
      phone.notifications = list;
    }
    // Location goes to Ultron only when the question needs it.
    if (NATIVE?.location && /\b(where am i|location|locate|which (area|place|city)|address|near ?me|nearby|nearest|around here|weather|how far|distance|traffic|kahan|kaha hu)\b/i.test(text)) {
      const raw = String(NATIVE.location() || "");
      if (raw.startsWith("!")) phone.location = { error: raw.slice(1) };
      else { try { phone.location = JSON.parse(raw); } catch { phone.location = { error: "nofix" }; } }
      logEvent(`location: ${phone.location.error || `±${phone.location.acc} m`}`);
    }
    const out = await api("/api/chat", { message: text, history, phone, prefs: { style: prefs.style, lang: prefs.lang, brain: prefs.brain, title: prefs.title } });
    typing(false);
    // Calls dial at once instead of after a spoken sentence; the phone itself says who, or asks which person.
    const dial = NATIVE && !out.confirm && (out.actions || []).length === 1 && out.actions[0].native?.type === "call";
    if (dial) {
      store.history = [...store.history, { role: "user", text }]; busy = false; nativeTurn = false;
      const r = String(runAction(out.actions[0]) || "");
      if (!/^[!?]/.test(r)) { store.history = [...store.history, { role: "model", text: r }]; add("model", r); sleepSession(true); NATIVE.idle(); }
      return;
    }
    store.history = [...store.history, { role: "user", text }, { role: "model", text: out.reply }];
    if (out.model) { diag.model = out.model; diag.ms = `${(out.ms / 1000).toFixed(1)} s`; diag.tools = (out.tools || []).join(", ") || "none"; }
    add("model", out.reply, { err: out.error, animate: true, meta: out.model ? `${out.model} · ${diag.ms}` : "" });
    const after = (out.actions || []).filter((a) => a.camera || a.translate || a.screen);
    const later = (out.actions || []).filter((a) => a.leave);
    for (const a of (out.actions || []).filter((x) => !x.leave && !x.camera && !x.translate && !x.screen)) runAction(a);
    if (out.confirm) showConfirm(out.confirm);
    if (awake()) touch();
    busy = false;
    if (out.error) chime("error"); // no chime on normal replies: Ultron's voice is the signal
    buzz(out.error ? 40 : 10);
    $("caption").textContent = out.reply.slice(0, 160) + (out.reply.length > 160 ? "…" : "");
    nativeTurn = false;
    await say(out.reply);
    if (after.length) { busy = false; after.forEach(runAction); return; } // camera / translator take over the turn
    if (later.length) { later.forEach(runAction); if (NATIVE) { sleepSession(true); NATIVE.idle(); } return; } // went to another app
    if (awake()) { touch(); if (NATIVE) listenSoon(); }
  } catch (e) {
    typing(false); logEvent(`error: ${e.message.slice(0, 60)}`);
    add("model", e.message, { err: true }); chime("error");
    if (e.auth) openSettings("general");
  } finally {
    busy = false; if (!speaking) { idleState(); resumeHandsFree(); }
  }
}

function showConfirm(c) {
  pending = c;
  $("confirmText").textContent = c.summary;
  $("confirm").hidden = false;
  buzz([20, 60, 20]);
}
async function decide(ok, silent = false) {
  const p = pending; pending = null; $("confirm").hidden = true;
  if (!p) return;
  try {
    const out = await api("/api/confirm", { id: p.id, ok });
    if (!silent) { add("model", out.reply, { animate: true }); chime(ok ? "done" : "error"); await say(out.reply); }
    (out.actions || []).forEach(runAction);
  } catch (e) { add("model", e.message, { err: true }); }
  if (!silent && awake() && NATIVE) { touch(); listenSoon(); }
}
$("confirmYes").onclick = () => (live.pending.length ? liveCard(true) : decide(true));
$("confirmNo").onclick = () => (live.pending.length ? liveCard(false) : decide(false));

// ---------------- speech in ----------------
const SR = window.SpeechRecognition || window.webkitSpeechRecognition;
let rec = null, recActive = false, handsFree = false, awakeUntil = 0, lastHeard = "";

function stopListening() {
  if (NATIVE && recActive) { NATIVE.stopListen(); recActive = false; $("micBtn").classList.remove("live"); return; }
  if (rec && recActive) { try { rec.abort(); } catch { /* ignore */ } }
  recActive = false; $("micBtn").classList.remove("live");
}
// One pending "listen again" at a time; after Ultron speaks we wait for the speaker to go quiet (no self-echo).
let listenTimer = 0, listenAt = 0;
function listenSoon(ms = 650) {
  clearTimeout(listenTimer);
  listenTimer = setTimeout(() => { if (awake() && !busy && !speaking && !recActive) listen(false); }, ms);
}
function listen(continuous) {
  if (NATIVE) {
    if (speaking || busy) return;
    if (recActive && Date.now() - listenAt < 12000) return; // already listening
    clearTimeout(listenTimer);
    recActive = true; nativeTurn = true; listenAt = Date.now();
    logEvent("listening");
    setState("listening", "LISTENING", "Listening…");
    NATIVE.listen(translator ? translator.rec : prefs.recLang);
    return;
  }
  if (!SR) { toast("Voice needs Chrome on Android. You can type instead."); return; }
  if (recActive || speaking || busy) return;
  rec = new SR();
  rec.lang = prefs.recLang; rec.interimResults = true; rec.continuous = continuous; rec.maxAlternatives = 1;
  rec.onstart = () => {
    recActive = true;
    if (!continuous) setState("listening", "LISTENING", "Listening…");
    else if (awake()) setState("listening", "LISTENING", "Listening… go ahead");
  };
  rec.onresult = (ev) => {
    let fin = "", interim = "";
    for (let i = ev.resultIndex; i < ev.results.length; i++) {
      const t = ev.results[i][0].transcript;
      if (ev.results[i].isFinal) fin += t; else interim += t;
    }
    const isAwake = !continuous || awake();
    if (interim && isAwake) touch();
    if (interim && (isAwake || wakeRe().test(interim))) {
      $("caption").textContent = interim.trim(); $("caption").classList.remove("dim");
      if (R.state !== "listening") setState("listening", "LISTENING");
    }
    if (fin) heard(fin.trim(), continuous);
  };
  rec.onerror = (ev) => {
    if (ev.error === "not-allowed") { toast("Allow the microphone for Ultron"); handsFree = false; updateHF(); }
  };
  rec.onend = () => {
    recActive = false;
    if (!busy && !speaking) {
      if (!continuous && lastHeard && !prefs.autoSend) { /* waiting for the user to send */ } else idleState();
    }
    resumeHandsFree();
  };
  try { rec.start(); } catch { recActive = false; }
}
function heard(text, continuous) {
  lastHeard = text;
  if (!continuous) {
    if (prefs.autoSend) return ask(text);
    $("form").hidden = false; $("input").value = text; $("input").focus(); return;
  }
  const re = wakeRe();
  if (re.test(text)) {
    const rest = text.replace(re, "").trim();
    wakeSession();
    chime("wake"); buzz(20);
    if (rest.length > 1) return ask(rest);
    warmUp();
    if (prefs.greet) { const lines = greetLines(); return say(lines[Math.floor(Math.random() * lines.length)]); }
    return setState("listening", "LISTENING", "Listening… go ahead");
  }
  if (awake()) return ask(text);
  // speech without the wake word while asleep: ignored
  idleState();
}
function resumeHandsFree() {
  if (NATIVE || !handsFree || busy || speaking) return; // the Android app has its own listener
  setTimeout(() => {
    if (handsFree && !busy && !speaking && !recActive) { idleState(); listen(true); }
  }, 300);
}
function updateHF() {
  if (NATIVE) {
    $("hfBtn").setAttribute("aria-pressed", String(Boolean(prefs.bgWake)));
    $("hfHint").textContent = prefs.bgWake ? 'Always listening · say "Ultron"' : "Background wake off";
    return;
  }
  $("hfBtn").setAttribute("aria-pressed", String(handsFree));
  $("hfHint").textContent = handsFree ? `Hands-free · say "${(prefs.wake.split(",")[0] || "Ultron").trim()}"` : "Hands-free off";
}
$("hfBtn").onclick = () => {
  if (NATIVE) {
    prefs.bgWake = !prefs.bgWake; savePrefs(); NATIVE.setWake(prefs.bgWake); updateHF(); buzz(10);
    toast(prefs.bgWake ? "Background wake on · say \"Ultron\" anytime" : "Background wake off");
    return;
  }
  handsFree = !handsFree; updateHF(); buzz(10);
  if (handsFree) { awakeUntil = 0; chime("listen"); resumeHandsFree(); } else { stopListening(); sleepSession(true); }
  idleState();
};
async function tapTalk() {
  if (isKilled()) { toast("Ultron is off — tap ⏻ to turn it on"); return; }
  if (live.on) { stopLive(); return; } // tap again to end a live conversation
  if (speaking) { stopSpeaking(); return; }
  if (liveWanted() && !busy && store.pw && navigator.onLine && await startLive()) return;
  if (busy) return;
  stopListening(); chime("listen"); buzz(10);
  wakeSession(); warmUp();
  if (NATIVE) listenSoon(120); else setTimeout(() => listen(false), 120);
}
$("micBtn").onclick = tapTalk;
$("core").onclick = tapTalk;
$("kbBtn").onclick = () => { $("form").hidden = !$("form").hidden; if (!$("form").hidden) $("input").focus(); };
$("form").onsubmit = (e) => { e.preventDefault(); ask($("input").value); };
$$("#chips button").forEach((b) => (b.onclick = () => ask(b.dataset.say)));

// ---------------- Control Center ----------------
function openSettings(tab) {
  $("sheet").hidden = false;
  if (tab) showTab(tab);
  $("pw").value = store.pw;
  refreshStatus(); loadMemory(); renderDiag(); renderNative();
}
function closeSettings() { $("sheet").hidden = true; }
function showTab(name) {
  $$(".tabs button").forEach((b) => b.classList.toggle("on", b.dataset.tab === name));
  $$(".panel").forEach((p) => p.classList.toggle("on", p.dataset.panel === name));
  if (name === "memory") loadMemory();
  if (name === "advanced") { renderDiag(); renderNative(); }
  if (name === "listen") renderWake();
}
$("openSettings").onclick = () => openSettings();
$("statusPill").onclick = () => openSettings("links");
$("closeSettings").onclick = closeSettings;
$("sheet").onclick = (e) => { if (e.target === $("sheet")) closeSettings(); };
$$(".tabs button").forEach((b) => (b.onclick = () => showTab(b.dataset.tab)));

// bind generic inputs
function syncLabels() {
  $("rateVal").textContent = `${Number(prefs.rate).toFixed(2)}×`;
  $("depthVal").textContent = `${prefs.depth > 0 ? "+" : ""}${prefs.depth} Hz`;
  $("tRateVal").textContent = `${prefs.tRate > 0 ? "+" : ""}${prefs.tRate}%`;
  $("fxVal").textContent = Number(prefs.fx) === 0 ? "off" : `${Number(prefs.fx).toFixed(1)}×`;
  $("pitchVal").textContent = Number(prefs.pitch).toFixed(2);
  $("followVal").textContent = `${prefs.follow} s of silence`;
  $("ctxVal").textContent = `${prefs.context} messages`;
}
$$("[data-pref]").forEach((el) => {
  const k = el.dataset.pref;
  if (el.type === "checkbox") el.checked = Boolean(prefs[k]); else el.value = prefs[k];
  el.addEventListener(el.type === "range" || el.tagName === "INPUT" && el.type !== "checkbox" ? "input" : "change", () => {
    prefs[k] = el.type === "checkbox" ? el.checked : el.type === "range" ? Number(el.value) : el.value;
    savePrefs(); applyTheme(); syncLabels(); updateHF();
    if (["tVoice", "depth", "tRate", "title", "grammar", "bargeIn"].includes(k)) syncNative();
    if (["tVoice", "depth", "tRate", "title", "cloudVoice"].includes(k)) { clearTimeout(prefetchVoice.t); prefetchVoice.t = setTimeout(prefetchVoice, 2500); }
  });
});
$$("[data-seg]").forEach((seg) => {
  const k = seg.dataset.seg;
  const paint = () => $$("button", seg).forEach((b) => b.classList.toggle("on", b.dataset.v === prefs[k]));
  $$("button", seg).forEach((b) => (b.onclick = () => { prefs[k] = b.dataset.v; savePrefs(); paint(); applyTheme(); buzz(6); }));
  paint();
});
$("swatches").innerHTML = Object.entries(ACCENTS).map(([k, [a, , name]]) =>
  `<div><button data-accent="${k}" style="--c: rgb(${a})" aria-label="${name}"></button><label>${name}</label></div>`).join("");
const paintSw = () => $$("[data-accent]").forEach((b) => b.classList.toggle("on", b.dataset.accent === prefs.accent));
$$("[data-accent]").forEach((b) => (b.onclick = () => { prefs.accent = b.dataset.accent; savePrefs(); applyTheme(); paintSw(); buzz(8); }));
paintSw();
$("voiceSel").onchange = () => { prefs.voice = $("voiceSel").value; savePrefs(); };
$("testVoice").onclick = () => { cloudFail = 0; say(`Hello ${prefs.title || "Sir"}. I am Ultron. All systems are online.`); };

$("savePw").onclick = async () => {
  store.pw = $("pw").value.trim();
  const ok = await refreshStatus();
  if (ok) syncNative();
  toast(ok ? "Unlocked ✓" : "That password didn't work");
  if (ok) { chime("done"); buzz(20); }
};
$("refreshStatus").onclick = () => refreshStatus().then((ok) => toast(ok ? "Status updated" : "Couldn't reach Ultron"));
$("connectGoogle").onclick = async () => {
  try { const { url } = await api("/api/google-auth"); if (url) location.href = url; } catch (e) { toast(e.message); }
};
$("connectIG").onclick = async () => {
  try { const { url } = await api("/api/ig-auth"); if (url) location.href = url; }
  catch {
    add("model", "Instagram needs a one-time setup before this button works: switch your Instagram to a free Creator account, then a free Meta developer app is created for Ultron. Ask me to set up Instagram and I'll guide you step by step.");
    closeSettings();
  }
};
$("clearChat").onclick = () => { store.history = []; $("feed").innerHTML = ""; document.body.classList.remove("chatting"); toast("Conversation cleared"); };
$("resetPrefs").onclick = () => { localStorage.removeItem("ultron_prefs"); location.reload(); };
$("forgetDevice").onclick = () => {
  if (!confirm("Sign this phone out of Ultron? Your settings and chat on this phone will be cleared.")) return;
  ["ultron_pw", "ultron_history", "ultron_prefs"].forEach((k) => localStorage.removeItem(k));
  location.reload();
};

async function refreshStatus() {
  const pill = $("statusPill");
  if (!store.pw) { pill.className = "pill bad"; $("statusText").textContent = "Locked"; renderLinks(null); return false; }
  try {
    const s = await api("/api/status");
    const ready = s.gemini;
    pill.className = `pill ${ready ? "ok" : "bad"}`;
    $("statusText").textContent = ready ? "Online" : "No brain key";
    diag.google = s.google ? "connected" : "not connected";
    diag.memory = `${s.memory}${s.memories != null ? ` · ${s.memories} items` : ""}${s.memoryError ? ` · ${s.memoryError}` : ""}`;
    renderLinks(s); renderDiag();
    return true;
  } catch (e) {
    pill.className = "pill bad"; $("statusText").textContent = e.auth ? "Locked" : "Offline";
    renderLinks(null); return false;
  }
}
function renderLinks(s) {
  const rows = [
    ["Gemini brain", s?.gemini, "Free tier"], ["Shared memory", s?.memory === "cloud", s ? `${s.memories ?? 0} items` : ""],
    ["Google · Gmail, Calendar, YouTube", s?.google, s?.googleApp ? (s.google ? "Connected" : "Tap Connect") : "Not set up"],
    ["Instagram · posts, comments, DMs", s?.instagram, s?.instagram ? "Connected" : s?.instagramApp ? "Tap Connect" : "Needs setup"], ["Facebook Page", s?.facebook, ""], ["Telegram", s?.telegram, ""],
  ];
  $("links").innerHTML = rows.map(([n, on, sub]) =>
    `<div class="link-row ${on ? "on" : ""}"><i></i><b>${esc(n)}</b><small>${esc(sub || (on ? "On" : "Off"))}</small></div>`).join("");
  $("connectGoogle").textContent = s?.google ? "Add or reconnect a Google account" : "Connect Google · Gmail, Calendar, YouTube";
  renderAccounts(s?.accounts || []);
  $("connectIG").textContent = s?.instagram ? "Reconnect Instagram" : "Connect Instagram";
}
function renderAccounts(list) {
  $("mailAccounts").innerHTML = list.map((a) => `<div class="link-row ${a.ok ? "on" : ""}"><i></i><b>${esc(a.email)}</b><small>${a.ok ? (a.main ? "Main · Calendar, YouTube" : "Gmail") : "Sign in again"}</small>${a.main ? "" : `<button class="btn ghost" data-drop="${esc(a.email)}">Remove</button>`}</div>`).join("");
  $$("[data-drop]").forEach((b) => (b.onclick = async () => {
    if (!confirm(`Stop following ${b.dataset.drop}? Nothing in that mailbox is deleted.`)) return;
    try { const r = await api("/api/mail", { op: "remove", email: b.dataset.drop }); if (r.error) toast(r.error); else renderAccounts(r.accounts); } catch (e) { toast(e.message); }
  }));
}

// New mail in every account: reply drafts are prepared when Ultron opens (and on the phone when Gmail notifies).
async function checkMail() {
  if (!prefs.autoDraft || !store.pw || isKilled()) return;
  const last = Number(localStorage.getItem("ultron_mail") || 0);
  if (Date.now() - last < 15 * 60000) return;
  localStorage.setItem("ultron_mail", String(Date.now()));
  try {
    const { drafts = [] } = await api("/api/mail", { op: "check" });
    if (drafts.length) add("model", `Reply drafts are ready in Gmail › Drafts. Check them before you send:\n${drafts.map((d) => `• ${d.from}: ${d.gist}${d.account ? ` (${d.account})` : ""}`).join("\n")}`);
  } catch (e) { logEvent(`mail: ${e.message.slice(0, 60)}`); }
}
setTimeout(checkMail, 6000);

function renderDiag() {
  const rows = { "Last model": diag.model, "Response time": diag.ms, "Tools used": diag.tools, Google: diag.google,
    Memory: diag.memory, Voices: `${voices.length} available`, "Speech input": NATIVE ? "Android recognizer" : SR ? "supported" : "not supported",
    "Running as": NATIVE ? `Android app v${NATIVE.version()}` : matchMedia("(display-mode: standalone)").matches ? "installed web app" : "browser tab" };
  $("diag").innerHTML = Object.entries(rows).map(([k, v]) => `<span>${esc(k)}</span><b>${esc(v)}</b>`).join("") +
    `<span>Recent events</span><b style="white-space:pre-line;font-weight:400">${esc(events.slice(-12).join("\n") || "none yet")}</b>`;
}

$("aboutSave")?.addEventListener("click", async () => {
  try { await api("/api/memory", { action: "about", text: $("aboutMe").value }); toast("About me saved"); buzz(10); }
  catch (e) { toast(e.message); }
});
async function loadMemory() {
  if (!store.pw) { $("memList").innerHTML = '<p class="note">Unlock first.</p>'; return; }
  try {
    const { items, about = "" } = await api("/api/memory");
    if (document.activeElement !== $("aboutMe")) $("aboutMe").value = about;
    $("memCount").textContent = `· ${items.length}`;
    $("memList").innerHTML = items.length ? items.map((m) =>
      `<div class="mem"><span class="tag">${esc(m.kind)}</span><p>${esc(m.text)}${m.phone ? ` · ${esc(m.phone)}` : ""}</p><button data-del="${m.id}" aria-label="Delete">✕</button></div>`).join("")
      : '<p class="note">Nothing yet. Teach Ultron a rule above, or say "remember that…".</p>';
    $$("[data-del]").forEach((b) => (b.onclick = async () => {
      await api("/api/memory", { action: "delete", id: b.dataset.del }); buzz(10); loadMemory();
    }));
  } catch (e) { $("memList").innerHTML = `<p class="note">${esc(e.message)}</p>`; }
}
$("memAdd").onclick = async () => {
  const text = $("memText").value.trim();
  if (!text) return;
  try { await api("/api/memory", { action: "add", kind: prefs.memKind, text }); $("memText").value = ""; toast("Saved to memory"); loadMemory(); }
  catch (e) { toast(e.message); }
};

// install prompt
let installEvt = null;
addEventListener("beforeinstallprompt", (e) => { e.preventDefault(); installEvt = e; $("installBtn").hidden = false; });
$("installBtn").onclick = async () => { if (installEvt) { installEvt.prompt(); installEvt = null; $("installBtn").hidden = true; } };

// ---------------- Android app bridge ----------------
if (NATIVE) {
  document.body.classList.add("native");
  window.__ultronHeard = (text, final, err) => {
    if (!final) { if (text) { touch(); $("caption").textContent = text; $("caption").classList.remove("dim"); } return; }
    recActive = false; $("micBtn").classList.remove("live");
    if (text && text.trim()) {
      const why = rejectHeard(text.trim());
      if (why) { logEvent(`ignored ${why}: "${text.trim().slice(0, 30)}"`); if (awake() && !busy && !speaking) listenSoon(300); return; }
      logEvent(`heard: "${text.trim().slice(0, 40)}"`); lastHeard = text; if (awake()) touch(); return ask(text.trim());
    }
    if (err) logEvent(`listen ended: ${err}`);
    nativeTurn = false;
    // silence: keep listening until the 60 s window closes, then sleep until "Ultron"
    if (awake() && !busy && !speaking) listenSoon(err === "e8" ? 900 : 400);
    else idleState();
  };
  window.__ultronListening = () => setState("listening", "LISTENING");
  window.__ultronLevel = (rms) => { R.pulse = Math.max(R.pulse, Math.min(1, (rms + 2) / 10)); };
  window.__ultronWake = async () => {
    if (isKilled()) return;
    logEvent(`wake word${NATIVE.isLocked?.() ? " (locked)" : ""}`);
    if (live.on) { live.last = Date.now(); return; }
    if (liveWanted() && !busy && store.pw && navigator.onLine) {
      if (speaking) stopSpeaking();
      if (await startLive()) return; // instant human-like mode; falls back to normal below if it can't connect
    }
    if (busy) { wakeSession(); return; } // already answering: just keep the session open
    const already = awake();
    if (speaking) stopSpeaking();
    chime("wake"); buzz(20);
    wakeSession();
    if (already) { listenSoon(300); return; } // "Ultron" again mid-conversation: just listen, no second greeting
    warmUp();
    const lines = greetLines();
    const go = () => listenSoon(500);
    if (prefs.greet) say(lines[Math.floor(Math.random() * lines.length)]).then(go); else go();
  };
  window.__ultronStatus = () => renderNative();
  // A phone call is ringing: Ultron stops talking/listening at once (the call announcement takes over).
  // "Ultron" said while Ultron was talking: stop and listen.
  window.__ultronBarge = () => {
    if (!speaking) return;
    stopSpeaking(); chime("wake"); buzz(20); logEvent("interrupted by voice");
    wakeSession(); setState("listening", "LISTENING", "Go ahead…");
    listenSoon(250);
  };
  window.__ultronCall = (state) => {
    logEvent(`call: ${state}`);
    if (state === "ringing") { stopSpeaking(); stopListening(); typing(false); if (awake()) sleepSession(true); }
  };
}

function nativeStatus() { try { return JSON.parse(NATIVE.status()); } catch { return null; } }
function renderNative() {
  const card = $("nativeCard"); if (!card) return;
  const s = nativeStatus(); if (!s) return;
  const row = (ok, name, sub, fix) => `<div class="link-row ${ok ? "on" : ""}"><i></i><b>${esc(name)}</b>` +
    (ok ? `<small>${esc(sub || "On")}</small>` : `<button class="btn sm" data-setup="${fix}">Fix</button>`) + "</div>";
  $("nativeRows").innerHTML =
    row(s.mic, "Microphone", "", "permissions") +
    row(s.notifications, "Notifications", "", "permissions") +
    (s.access === undefined ? "" : (s.access || !s.accessOn) ? row(s.access, "Screen & typing helper", "“What am I looking at?” · grammar bubble", "access")
      : `<div class="link-row warn"><i></i><b>Screen & typing helper</b><small>Switched on, but Android paused it. Tap Restart, turn Ultron off and on again.</small><button class="btn sm" data-setup="access">Restart</button></div>`) +
    (s.location === undefined ? "" : row(s.location, "Location", "For “where am I”, weather here, nearby", "location")) +
    row(s.overlay, "Open over other apps", "Wake opens Ultron", "overlay") +
    row(s.battery, "Battery unrestricted", "Keeps listening", "battery") +
    row(s.notify, "Read notifications", "WhatsApp, Instagram, YouTube, calls", "notify") +
    row(s.phone, "Contacts, calls & SMS", "Call or text anyone by name", "phone") +
    row(/listening|paused|command/.test(s.wake), "Wake word", s.wake, "permissions") +
    `<p class="note" style="margin:4px 2px 0">Wake listener last heard: ${esc(s.heard || "nothing yet")}</p>` +
    (s.callLog ? `<p class="note" style="margin:8px 2px 0;white-space:pre-line"><b>Last call</b>\n${esc(s.callLog)}</p>` : "");
  $$("[data-setup]", card).forEach((b) => (b.onclick = () => NATIVE.setup(b.dataset.setup)));
  const ct = $("callsToggle"); if (ct) { ct.checked = s.calls !== false; ct.onchange = () => NATIVE.setCalls(ct.checked); }
}
async function checkUpdate() {
  try {
    const { version } = await (await fetch("/app-version.json", { cache: "no-store" })).json();
    if (NATIVE && version > NATIVE.version()) { $("updateApp").hidden = false; toast("A new Ultron app update is ready"); }
    const standalone = matchMedia("(display-mode: standalone)").matches;
    if (!NATIVE) $("getApp").hidden = standalone || !/Android/i.test(navigator.userAgent);
  } catch { /* no app published yet */ }
}

// ---------------- wake word: modes + training (Android app) ----------------
const MODE_NOTE = {
  smart: "Recommended. Listens while the screen is on, for 10 minutes after it goes off, and while charging. Then it rests to save battery until you turn the screen on. Also pauses if the phone gets warm, the battery drops below 25%, or Battery Saver is on.",
  screen: "Lowest battery. Listens only while the screen is on (and while charging).",
  always: "Listens all the time, even with the screen off for hours. Uses the most battery. Still pauses if the phone gets warm.",
  off: "Wake word off. Tap the core or use the mic button to talk.",
};
function engineText(st) {
  const w = String(st.wake || "off");
  if (/listening/.test(w)) return [true, "Ready · listening for \"Ultron\""];
  if (/resting/.test(w)) return [true, "Ready · resting (screen off)"];
  if (/paused|command|ready/.test(w)) return [true, "Ready"];
  if (/download/.test(w)) return [false, `Setting up · ${w.replace("downloading ", "")} downloaded`];
  if (/unpacking|loading/.test(w)) return [false, "Setting up · almost done"];
  if (/error/.test(w)) return [false, w.replace("error: ", "Problem: ")];
  return [false, st.mic === false ? "Microphone not allowed" : "Not running"];
}
function renderWake() {
  setTimeout(renderVoiceId, 0);
  if (!NATIVE) return;
  const s = nativeStatus() || {};
  const [ok, txt] = engineText(s);
  $("wakeEngine").classList.toggle("on", ok);
  $("wakeEngineText").textContent = txt;
  $("retryWake").hidden = ok || /Setting up/.test(txt);
  const mode = s.wakeMode || "smart";
  $("retryWake").onclick = () => { NATIVE?.retryWake?.(); toast("Retrying setup…"); setTimeout(renderWake, 800); };
  $$("#wakeModeSeg button").forEach((b) => b.classList.toggle("on", b.dataset.mode === mode));
  $("wakeModeNote").textContent = MODE_NOTE[mode] || "";
  const ph = s.phrases || [];
  $("wakeLearned").innerHTML = ph.length
    ? `Learned from your voice: ${ph.map((p) => `<b>“${esc(p)}”</b>`).join(", ")} · <a href="#" id="resetWake" style="color:rgb(var(--a))">reset</a>`
    : "";
  const r = $("resetWake"); if (r) r.onclick = (e) => { e.preventDefault(); NATIVE.clearWakePhrases(); renderWake(); toast("Voice training cleared"); };
}
// One timer only, outside renderWake: inside it, every refresh started another one and they multiplied.
setInterval(() => { if (NATIVE && !$("sheet").hidden && $$(".panel.on")[0]?.dataset.panel === "listen") renderWake(); }, 1500);
$$("#wakeModeSeg button").forEach((b) => (b.onclick = () => { NATIVE?.setWakeMode(b.dataset.mode); buzz(8); setTimeout(renderWake, 150); }));
const COMMON = /^(the|a|an|and|on|i|you|yes|no|ok|okay|hello|hi|hey|what|is|it|to|of|in|that|this)$/;
$("trainWake").onclick = async () => {
  if (!NATIVE?.trainWake) { $("trainStatus").textContent = "Update the Ultron app first: ⚙ › Advanced › Install the new app update."; return; }
  const st = nativeStatus() || {};
  const [ready, txt] = engineText(st);
  if (!ready) {
    $("trainStatus").textContent = /Setting up/.test(txt) ? `The wake engine is still setting up (${txt.replace("Setting up · ", "")}). Keep Ultron open on Wi-Fi for a minute, then try again.` : `The wake engine isn't running (${txt}). Tap Retry setup above.`;
    $("retryWake").hidden = /Setting up/.test(txt);
    return;
  }
  const btn = $("trainWake"); btn.disabled = true;
  let learnedNow = 0;
  const LINES = ["Ultron", "Ultron", "Ultron", "Ultron, what's the weather today?", "Ultron, call my mom"];
  for (let i = 1; i <= LINES.length; i++) {
    $("trainStatus").textContent = `Say “${LINES[i - 1]}” now… (${i}/${LINES.length})`; chime("listen"); buzz(15);
    const heard = await new Promise((res) => {
      const to = setTimeout(() => { window.__ultronTrained = null; res(""); }, 12000);
      window.__ultronTrained = (x, why) => { clearTimeout(to); window.__ultronTrained = null; if (why) logEvent(`training: ${why}`); res(String(x || "").toLowerCase().trim()); };
      NATIVE.trainWake();
    });
    const kept = heard ? String(NATIVE.addWakePhrase(heard) || "") : ""; // the phone keeps it only if it sounds like "Ultron"
    if (kept) { learnedNow++; $("trainStatus").textContent = `Heard “${kept}” ✓`; }
    else $("trainStatus").textContent = heard ? `Heard “${heard}” — that's not “Ultron”, skipped (other voices or noise?)` : "Didn't catch that";
    await new Promise((r) => setTimeout(r, 1100));
  }
  btn.disabled = false;
  NATIVE.idle();
  $("trainStatus").textContent = learnedNow ? `Done — Ultron learned ${learnedNow} way${learnedNow > 1 ? "s" : ""} your voice says its name.` : "Couldn't hear clearly. Try again in a quieter spot, about a foot from the phone.";
  renderWake(); renderVoiceId();
};

// ---------------- voice ID ----------------
function renderVoiceId() {
  if (!NATIVE?.voiceId || !$("voiceIdCard")) return;
  let v; try { v = JSON.parse(NATIVE.voiceId()); } catch { return; }
  $("voiceIdOn").checked = v.on;
  $$("#voiceStrictSeg button").forEach((b) => b.classList.toggle("on", b.dataset.v === v.strict));
  $("voiceIdNote").textContent = !v.ready ? "Voice model is downloading (first time, ~14 MB)…"
    : v.samples < 3 ? `Not trained yet (${v.samples} samples): tap “Teach Ultron my voice” above.`
    : `Trained on ${v.samples} samples.${v.last >= 0 ? ` Last match ${Math.round(v.last * 100)}%.` : ""} Others saying "Ultron" are ignored.`;
}
$("voiceIdOn")?.addEventListener("change", (e) => { NATIVE?.setVoiceId?.(e.target.checked, document.querySelector("#voiceStrictSeg button.on")?.dataset.v || "normal"); renderVoiceId(); });
$$("#voiceStrictSeg button").forEach((b) => (b.onclick = () => { NATIVE?.setVoiceId?.($("voiceIdOn").checked, b.dataset.v); renderVoiceId(); buzz(8); }));
$("voiceReset")?.addEventListener("click", () => { NATIVE?.clearVoice?.(); renderVoiceId(); toast("Voice forgotten — tap Teach Ultron my voice"); });

// ---------------- start ----------------
if (isKilled()) applyKilled(true);
// On opening Ultron, say plainly that the helper is on (not when the wake word opened it: he is about to speak).
if (NATIVE) setTimeout(() => {
  if (!nativeStatus()?.accessOn || awake()) return;
  if (NATIVE.helperPopup) NATIVE.helperPopup(); else toast("Accessibility helper is ON. Payment apps may block payments until you turn it off.");
}, 2500);
if (NATIVE?.clearVoice && !prefs.voiceV2) { NATIVE.clearVoice(); prefs.voiceV2 = true; savePrefs(); }
applyTheme(); syncLabels(); updateHF(); idleState();
for (const h of store.history.slice(-12)) add(h.role, h.text);
if (!store.pw) openSettings("general"); else refreshStatus();
if (new URLSearchParams(location.search).has("google")) toast("Google connected ✓");
if (new URLSearchParams(location.search).has("instagram")) toast("Instagram connected ✓");
if (/[?&](google|instagram)=/.test(location.search)) history.replaceState(null, "", location.pathname + (NATIVE ? "?app=android" : ""));
if (!NATIVE && prefs.autoHF && SR) { handsFree = true; updateHF(); resumeHandsFree(); }
if ("serviceWorker" in navigator) navigator.serviceWorker.register("/sw.js").catch(() => {});
setTimeout(prefetchVoice, 3000);
addEventListener("online", () => prefetchVoice());
function syncNative() {
  if (!NATIVE) return;
  NATIVE.setAuth?.(store.pw);
  NATIVE.setGrammar?.(Boolean(prefs.grammar));
  NATIVE.setAutoDraft?.(Boolean(prefs.autoDraft));
  NATIVE.setBargeIn?.(Boolean(prefs.bargeIn));
  NATIVE.setVoice?.(prefs.tVoice, Number(prefs.depth) || -12, Number(prefs.tRate) || -6, prefs.title || "Sir");
}
if (NATIVE) {
  NATIVE.ready(); NATIVE.setWake(Boolean(prefs.bgWake)); renderNative(); syncNative();
  $("assistBtn").onclick = () => NATIVE.setup("assistant");
  setInterval(() => { if (!$("sheet").hidden) renderNative(); }, 2000);
}
$("getApp").onclick = () => openSettings("advanced");
checkUpdate();
