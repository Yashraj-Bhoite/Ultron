// Battery: the orb rests when nobody looks at it, and the wake word settings never multiply their timer.
import assert from "node:assert";
import { readFileSync } from "node:fs";
const src = readFileSync(new URL("../public/app.js", import.meta.url), "utf8").replace(/\r/g, "");
const cut = (a, b) => src.slice(src.indexOf(a), src.indexOf(b));

// ---- orb, on a fake clock ----
let now = 0, id = 0, frames = 0, wakes = 0; const timers = new Map();
const setTimeout = (fn, ms) => { timers.set(++id, { fn, at: now + ms }); return id; }, clearTimeout = (i) => timers.delete(i);
const requestAnimationFrame = (fn) => setTimeout(() => fn(now), 8);
const run = (ms) => {
  const end = now + ms;
  for (;;) { const [i, t] = [...timers].sort((a, b) => a[1].at - b[1].at)[0] || []; if (!t || t.at > end) break; timers.delete(i); now = t.at; wakes++; t.fn(); }
  now = end;
};
const grad = { addColorStop() {} };
const ctx = new Proxy({}, { get: (_, k) => (k === "clearRect" ? () => { frames++; } : () => grad), set: () => true });
const els = { sheet: { hidden: true } }, classes = new Set();
const el = () => ({ getContext: () => ctx, clientWidth: 300, clientHeight: 300, classList: { toggle() {} } });
const $ = (k) => (els[k] ||= el()), document = { hidden: false, body: { classList: { contains: (c) => classes.has(c) } } };
let touch; const addEventListener = (_, fn) => { touch = fn; };
const { setState } = new Function("$", "document", "prefs", "NATIVE", "navigator", "accentRGB", "accent2RGB", "performance", "addEventListener", "setTimeout", "clearTimeout", "requestAnimationFrame", "devicePixelRatio",
  cut("// ---------------- reactor (canvas)", "// ---------------- clock") + "\nreturn { setState };")($, document, { calm: false }, {}, { userAgent: "Android" }, [0, 0, 0], [0, 0, 0], { now: () => now }, addEventListener, setTimeout, clearTimeout, requestAnimationFrame, 1);
const count = (ms) => { frames = wakes = 0; run(ms); return frames; };
const near = (n, lo, hi, what) => assert.ok(n >= lo && n <= hi, `${what}: ${n}`);
near(count(10000), 100, 130, "asleep but visible, frames in 10 s");
run(11000);
assert.equal(count(60000), 0, "left alone: no frames"); near(wakes, 55, 65, "left alone, wake-ups in 60 s");
touch(); near(count(5000), 50, 65, "moves again on touch");
setState("speaking", "SPEAKING"); near(count(10000), 220, 250, "talking, frames in 10 s");
assert.ok(timers.size <= 1, "one drawing loop only");
els.sheet.hidden = false; run(100); assert.equal(count(5000), 0, "behind settings"); els.sheet.hidden = true;
document.hidden = true; run(1100); assert.equal(count(5000), 0, "in the background"); document.hidden = false;
run(1100); classes.add("killed"); run(100); assert.equal(count(5000), 0, "switched off");

// ---- settings: refreshing the wake word panel starts no timers ----
const body = cut("function renderWake() {", "// One timer only");
assert.ok(body.length > 200); assert.ok(!body.includes("setInterval"), "renderWake must not start timers");
assert.equal(src.split('dataset.panel === "listen") renderWake()').length, 2);
console.log("battery: ok");
