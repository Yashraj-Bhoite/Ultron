-- Ultron shared memory. Paste into Supabase > SQL Editor > Run (once).
create table if not exists kv (
  k text primary key,
  v jsonb,
  updated_at timestamptz default now()
);
create table if not exists ultron_memory (
  id bigserial primary key,
  kind text not null,              -- rule | note | contact | shortcut
  text text not null,
  data jsonb default '{}'::jsonb,
  source text default 'phone',     -- phone | laptop
  created_at timestamptz default now()
);
-- Lock both tables: only Ultron's server (secret key) can read or write them.
alter table kv enable row level security;
alter table ultron_memory enable row level security;
