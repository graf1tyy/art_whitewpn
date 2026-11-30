create table if not exists public.art_admins (
  user_id uuid primary key references auth.users(id) on delete cascade,
  created_at timestamptz not null default now()
);

create table if not exists public.art_devices (
  installation_id uuid primary key,
  app_version text not null default 'unknown',
  android_sdk smallint,
  first_seen timestamptz not null default now(),
  last_seen timestamptz not null default now(),
  is_online boolean not null default false,
  last_server_ref text,
  last_event text not null default 'app_started'
);

create table if not exists public.art_events (
  id bigint generated always as identity primary key,
  installation_id uuid not null references public.art_devices(installation_id) on delete cascade,
  event_type text not null,
  event_code text not null,
  server_ref text,
  app_version text not null,
  created_at timestamptz not null default now()
);

create table if not exists public.art_servers (
  server_ref text primary key check (server_ref ~ '^[0-9a-f]{16}$'),
  first_seen_at timestamptz not null default now(),
  last_seen_at timestamptz not null default now(),
  last_success_at timestamptz,
  last_failure_at timestamptz,
  success_count bigint not null default 0,
  failure_count bigint not null default 0
);

create index if not exists art_devices_last_seen_idx on public.art_devices(last_seen desc);
create index if not exists art_events_created_at_idx on public.art_events(created_at desc);
create index if not exists art_events_installation_idx on public.art_events(installation_id, created_at desc);
create index if not exists art_events_type_idx on public.art_events(event_type, created_at desc);
create index if not exists art_servers_last_seen_idx on public.art_servers(last_seen_at desc);

create or replace function public.is_art_admin()
returns boolean
language sql
stable
security definer
set search_path = public, auth
as $$
  select exists (
    select 1 from public.art_admins where user_id = auth.uid()
  );
$$;

alter table public.art_admins enable row level security;
alter table public.art_devices enable row level security;
alter table public.art_events enable row level security;
alter table public.art_servers enable row level security;

drop policy if exists "ART admins can read devices" on public.art_devices;
create policy "ART admins can read devices"
  on public.art_devices for select to authenticated
  using (public.is_art_admin());

drop policy if exists "ART admins can read events" on public.art_events;
create policy "ART admins can read events"
  on public.art_events for select to authenticated
  using (public.is_art_admin());

drop policy if exists "ART admins can read servers" on public.art_servers;
create policy "ART admins can read servers"
  on public.art_servers for select to authenticated
  using (public.is_art_admin());

revoke all on public.art_admins from anon, authenticated;
revoke insert, update, delete on public.art_devices, public.art_events, public.art_servers from anon, authenticated;
grant select on public.art_devices, public.art_events, public.art_servers to authenticated;
grant all on public.art_admins, public.art_devices, public.art_events, public.art_servers to service_role;
grant usage, select on sequence public.art_events_id_seq to service_role;
revoke all on function public.is_art_admin() from public, anon;
grant execute on function public.is_art_admin() to authenticated;

comment on table public.art_devices is 'Pseudonymous ART app installations. No IP, DNS, destination or traffic content is stored.';
comment on table public.art_events is 'Allow-listed technical events only. No raw device logs or user traffic.';
comment on table public.art_servers is 'Server health derived from anonymized ART outbound fingerprints.';
