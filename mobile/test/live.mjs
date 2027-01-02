// Live voice on the phone page, with a fake Gemini socket: parallel tasks, approvals in order, reconnecting.
import assert from "node:assert";
import { readFileSync } from "node:fs";
const src = readFileSync(new URL("../public/app.js", import.meta.url), "utf8").replace(/\r/g, "");
const code = src.slice(src.indexOf("// ---------------- Live voice"), src.indexOf("// ---------------- your screen"));
const wait = (ms) => new Promise((r) => setTimeout(r, ms));
// Wait for the condition itself, not a guessed delay, so a busy computer can't fail the test.
const until = async (ok) => { for (let i = 0; i < 400 && !ok(); i++) await wait(5); };
const sockets = [], confirms = [], jobs = {}; let refuse = () => false;
class WebSocket {
  constructor() { this.readyState = 0; this.sent = []; sockets.push(this); setTimeout(() => { this.readyState = 1; this.onopen(); }, 1); }
  send(x) { const m = JSON.parse(x); this.sent.push(m); if (m.setup) setTimeout(() => (refuse(m.setup) ? this.drop(1008) : this.push({ setupComplete: {} })), 1); }
  push(m) { return this.onmessage({ data: JSON.stringify(m) }); }
  drop(code) { this.readyState = 3; this.onclose({ code, reason: "" }); }
  close() { if (this.readyState !== 3) { this.readyState = 3; setTimeout(() => this.onclose({ code: 1000, reason: "" }), 0); } }
}
const els = {}; const $ = (id) => (els[id] ||= { hidden: true, textContent: "" });
const api = async (path, b) => {
  if (path === "/api/live") return { token: "t", models: ["gemini-live-1", "gemini-2.5-flash-native-audio-x"].filter((m) => !b.skip.includes(m)), system: "s", tools: [{ name: "slow" }, { name: "confirm_pending" }] };
  if (path === "/api/confirm") { confirms.push(b); return { reply: `did ${b.id}` }; }
  return new Promise((res) => { jobs[b.name] = res; });
};
const no = () => {};
// a fake phone whose microphone hears him before the connection is ready
let node, dialled = [], answer = ""; const NATIVE = { action: (j) => { dialled.push(JSON.parse(j).name); return answer; } };
class AudioContext { constructor() { this.audioWorklet = { addModule: async () => {} }; } createMediaStreamSource() { return { connect: no }; } async close() {} async suspend() {} }
class AudioWorkletNode { constructor() { node = this; this.port = {}; setTimeout(() => this.port.onmessage({ data: new Float32Array(1280) }), 0); } }
const live = new Function("WebSocket", "$", "api", "prefs", "store", "diag", "window", "navigator", "setInterval", "document", "NATIVE", "AudioContext", "AudioWorkletNode", "URL", "Blob",
  ...["wakeSession", "setState", "chime", "buzz", "logEvent", "toast", "sleepSession", "runAction", "touch", "add"], "awake", "R", "saidSinceLearn", "isKilled",
  code + "\nreturn { live, startLive, liveConnect, liveCard, stopLive };")(WebSocket, $, api, {}, { history: [] }, {}, {}, { mediaDevices: { getUserMedia: async () => ({ getTracks: () => [{ stop: no }] }) } }, no, { body: { classList: { add: no, remove: no } } }, NATIVE, AudioContext, AudioWorkletNode, { createObjectURL: no }, class {},
  no, no, no, no, no, no, no, no, no, no, () => false, {}, 0, () => false);
const L = live.live, tools = (ws) => ws.sent.filter((m) => m.toolResponse).flatMap((m) => m.toolResponse.functionResponses);
L.on = true; await live.liveConnect();
let ws = sockets.at(-1);
assert.deepEqual(ws.sent[0].setup.sessionResumption, {}); assert.ok(ws.sent[0].setup.contextWindowCompression);

// two tasks at once: the quick one answers first, without waiting for the slow one
ws.push({ toolCall: { functionCalls: [{ id: "1", name: "slow" }, { id: "2", name: "quick" }] } }); await wait(5);
assert.equal(L.running.size, 2);
jobs.quick({ result: "q" }); await wait(5);
assert.deepEqual(tools(ws).map((x) => x.id), ["2"]);

// two approvals: "yes" answers the first, then the card moves to the second
ws.push({ toolCall: { functionCalls: [{ id: "3", name: "mail" }, { id: "4", name: "sms" }] } }); await wait(5);
jobs.mail({ result: "ready", confirm: { id: "A", summary: "Send mail" } }); await wait(2);
jobs.sms({ result: "ready", confirm: { id: "B", summary: "Send SMS" } }); await wait(5);
assert.equal($("confirmText").textContent, "Send mail"); assert.match(tools(ws).at(-1).response.result, /waiting first: Send mail/);
ws.push({ toolCall: { functionCalls: [{ id: "5", name: "confirm_pending", args: { ok: true } }] } }); await wait(5);
assert.deepEqual(confirms, [{ id: "A", ok: true }]); assert.equal($("confirmText").textContent, "Send SMS");
await live.liveCard(false); assert.deepEqual(confirms[1], { id: "B", ok: false }); assert.equal($("confirm").hidden, true);

// connection limit: same conversation continues on a new socket, and the slow task still answers
ws.push({ sessionResumptionUpdate: { resumable: true, newHandle: "H" } }); ws.push({ goAway: { timeLeft: "50s" } }); await until(() => L.ws !== ws && !L.resuming);
const ws2 = sockets.at(-1); assert.notEqual(ws2, ws); assert.equal(ws2.sent[0].setup.sessionResumption.handle, "H"); assert.equal(L.ws, ws2);
jobs.slow({ result: "s" }); await wait(5); assert.deepEqual(tools(ws2).map((x) => x.id), ["1"]);

// a cancelled task sends nothing back
ws2.push({ toolCall: { functionCalls: [{ id: "9", name: "gone" }] } }); await wait(5); ws2.push({ toolCallCancellation: { ids: ["9"] } });
jobs.gone({ result: "x" }); await wait(5); assert.ok(!tools(ws2).some((x) => x.id === "9"));

// the resume is refused: a new conversation starts, and a finished task is told as text, not as an unknown id
ws2.push({ toolCall: { functionCalls: [{ id: "10", name: "late" }] } }); await wait(5);
refuse = (s) => Boolean(s.sessionResumption.handle) || s.model.includes("live-1"); ws2.drop(1006); await until(() => L.ws && L.ws !== ws2 && !L.resuming);
const ws3 = sockets.at(-1); assert.equal(L.ws, ws3); assert.match(ws3.sent[0].setup.model, /2\.5/);
assert.equal(ws3.sent[0].setup.tools[0].functionDeclarations[0].behavior, "NON_BLOCKING");
jobs.late({ result: "late result" }); await wait(5);
assert.match(ws3.sent.at(-1).clientContent.turns[0].parts[0].text, /late result/); assert.equal(tools(ws3).length, 0);

live.stopLive(true); await wait(5); assert.equal(L.ws, null); assert.equal(sockets.at(-1), ws3, "no reconnect after stopping");
// calls: Gemini hears the phone's real answer, and a dialled call ends the voice session
live.stopLive(true); refuse = () => false; await live.startLive(); let w = sockets.at(-1);
const audio = (x) => x.sent.filter((m) => m.realtimeInput).length;
node.port.onmessage({ data: new Float32Array(1280) });
assert.equal(audio(w), 2, "what he said while connecting is sent too"); assert.equal(L.early.length, 0);
assert.equal(w.sent[0].setup.realtimeInputConfig.automaticActivityDetection.silenceDurationMs, 500);
const callTool = async (id, name) => { w.push({ toolCall: { functionCalls: [{ id, name: "phone_call" }] } }); await wait(5); jobs.phone_call({ result: "x", actions: [{ native: { type: "call", name } }] }); await wait(5); };
answer = "?I found 2 people: Rahul Sharma or Rahul Office. Which one?"; await callTool("c1", "Rahul");
assert.match(tools(w).at(-1).response.result, /Not done yet\. Ask him: I found 2 people/); assert.equal(L.on, true);
answer = "Calling Rahul Sharma."; await callTool("c2", "Rahul Sharma");
assert.equal(L.on, false); assert.deepEqual(dialled, ["Rahul", "Rahul Sharma"]);
console.log("live voice tests ok");
