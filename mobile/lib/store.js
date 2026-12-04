// Shared cloud memory in Supabase (free tier). The laptop Ultron reads/writes the same
// ultron_memory table, so rules and notes taught on the phone work on every PC too.
// Without Supabase keys it falls back to a temporary in-process store (lost on restart).
import { env, fetchJson } from "./util.js";

const mem = { kv: new Map(), rows: [], id: 0 };

export const cloudReady = () => Boolean(env("SUPABASE_URL") && env("SUPABASE_SERVICE_KEY"));

function sb(path, opts = {}) {
  const key = env("SUPABASE_SERVICE_KEY");
  const headers = { apikey: key, "Content-Type": "application/json", ...(opts.headers || {}) };
  if (key.startsWith("eyJ")) headers.Authorization = `Bearer ${key}`; // legacy service_role JWT
  return fetchJson(`${env("SUPABASE_URL").replace(/\/$/, "")}/rest/v1/${path}`, { ...opts, headers }, 10000);
}

export async function kvGet(k) {
  if (!cloudReady()) return mem.kv.get(k) ?? null;
  const rows = await sb(`kv?k=eq.${encodeURIComponent(k)}&select=v`);
  return rows[0]?.v ?? null;
}

export async function kvSet(k, v) {
  if (!cloudReady()) return void mem.kv.set(k, v);
  await sb("kv", {
    method: "POST",
    headers: { Prefer: "resolution=merge-duplicates,return=minimal" },
    body: JSON.stringify({ k, v, updated_at: new Date().toISOString() }),
  });
}

export async function kvDel(k) {
  if (!cloudReady()) return void mem.kv.delete(k);
  await sb(`kv?k=eq.${encodeURIComponent(k)}`, { method: "DELETE", headers: { Prefer: "return=minimal" } });
}

export async function memList(kind) {
  if (!cloudReady()) return mem.rows.filter((r) => !kind || r.kind === kind);
  const q = kind ? `&kind=eq.${encodeURIComponent(kind)}` : "";
  return sb(`ultron_memory?select=id,kind,text,data,source,created_at${q}&order=id.asc&limit=300`);
}

export async function memAdd(kind, text, data = {}, source = "phone") {
  if (!cloudReady()) {
    const row = { id: ++mem.id, kind, text, data, source, created_at: new Date().toISOString() };
    mem.rows.push(row);
    return row;
  }
  const rows = await sb("ultron_memory", {
    method: "POST",
    headers: { Prefer: "return=representation" },
    body: JSON.stringify({ kind, text, data, source }),
  });
  return rows[0];
}

export async function memDelete(id) {
  if (!cloudReady()) {
    mem.rows = mem.rows.filter((r) => r.id !== Number(id));
    return;
  }
  await sb(`ultron_memory?id=eq.${Number(id)}`, { method: "DELETE", headers: { Prefer: "return=minimal" } });
}
