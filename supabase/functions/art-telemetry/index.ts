import { createClient } from "npm:@supabase/supabase-js@2";

const allowedEvents = new Set([
  "app_open",
  "connect_attempt",
  "connected",
  "heartbeat",
  "disconnected",
  "connection_failed",
  "tunnel_verification_failed",
]);
const allowedCodes = new Set([
  "app_started",
  "consent_enabled",
  "connect_started",
  "https_verified",
  "connected",
  "vpn_stopped",
  "vpn_stopped_before_verified",
  "https_timeout",
]);
const uuidPattern = /^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i;
const serverPattern = /^[0-9a-f]{16}$/;

function json(body: unknown, status = 200) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "content-type": "application/json; charset=utf-8", "cache-control": "no-store" },
  });
}

Deno.serve(async (request: Request) => {
  if (request.method !== "POST") return json({ error: "method_not_allowed" }, 405);
  const length = Number(request.headers.get("content-length") || "0");
  if (length > 4096) return json({ error: "payload_too_large" }, 413);

  let body: Record<string, unknown>;
  try {
    const raw = await request.text();
    if (raw.length > 4096) return json({ error: "payload_too_large" }, 413);
    body = JSON.parse(raw);
  } catch {
    return json({ error: "invalid_json" }, 400);
  }

  const installationId = String(body.installation_id || "");
  const eventType = String(body.event_type || "");
  const eventCode = String(body.event_code || "");
  const appVersion = String(body.app_version || "unknown").slice(0, 40);
  const serverRef = body.server_ref == null ? null : String(body.server_ref);
  const androidSdk = Number(body.android_sdk || 0);

  if (!uuidPattern.test(installationId) || !allowedEvents.has(eventType) || !allowedCodes.has(eventCode)) {
    return json({ error: "invalid_event" }, 400);
  }
  if (!/^[0-9A-Za-z._+-]{1,40}$/.test(appVersion)) return json({ error: "invalid_version" }, 400);
  if (serverRef !== null && !serverPattern.test(serverRef)) return json({ error: "invalid_server_ref" }, 400);
  if (!Number.isInteger(androidSdk) || androidSdk < 0 || androidSdk > 100) return json({ error: "invalid_sdk" }, 400);

  const url = Deno.env.get("SUPABASE_URL");
  const serviceKey = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY");
  if (!url || !serviceKey) return json({ error: "server_not_configured" }, 503);
  const admin = createClient(url, serviceKey, { auth: { persistSession: false, autoRefreshToken: false } });

  const nowMs = Date.now();
  const now = new Date(nowMs).toISOString();
  const { data: previousDevice, error: previousDeviceError } = await admin.from("art_devices")
    .select("last_seen")
    .eq("installation_id", installationId)
    .maybeSingle();
  if (previousDeviceError) return json({ error: "temporarily_unavailable" }, 503);

  // Heartbeats are expected once a minute. Reject tight loops without storing
  // a permanent event row for every liveness packet.
  if (eventType === "heartbeat" && previousDevice?.last_seen &&
      nowMs - new Date(previousDevice.last_seen).getTime() < 20_000) {
    return json({ error: "rate_limited" }, 429);
  }

  const since = new Date(nowMs - 60_000).toISOString();
  const { count, error: rateError } = await admin.from("art_events")
    .select("id", { count: "exact", head: true })
    .eq("installation_id", installationId)
    .gte("created_at", since);
  if (rateError) return json({ error: "temporarily_unavailable" }, 503);
  if ((count || 0) >= 30) return json({ error: "rate_limited" }, 429);
  const deviceUpdate: Record<string, unknown> = {
    installation_id: installationId,
    app_version: appVersion,
    android_sdk: androidSdk,
    last_seen: now,
    last_event: eventType,
  };
  if (eventType === "connected" || eventType === "heartbeat") deviceUpdate.is_online = true;
  if (eventType === "disconnected" || eventType === "connection_failed" || eventType === "app_open") {
    deviceUpdate.is_online = false;
  }
  if (serverRef) deviceUpdate.last_server_ref = serverRef;

  const { error: deviceError } = await admin.from("art_devices").upsert(deviceUpdate, { onConflict: "installation_id" });
  if (deviceError) return json({ error: "write_failed" }, 503);

  // Keep the durable feed for meaningful connection changes and failures;
  // the liveness heartbeat updates the device/server rows only.
  if (eventType !== "heartbeat") {
    const { error: eventError } = await admin.from("art_events").insert({
      installation_id: installationId,
      event_type: eventType,
      event_code: eventCode,
      server_ref: serverRef,
      app_version: appVersion,
      created_at: now,
    });
    if (eventError) return json({ error: "write_failed" }, 503);
  }

  if (serverRef) {
    const { data: oldServer } = await admin.from("art_servers")
      .select("success_count,failure_count,last_success_at,last_failure_at")
      .eq("server_ref", serverRef).maybeSingle();
    const update: Record<string, unknown> = {
      server_ref: serverRef,
      last_seen_at: now,
      success_count: Number(oldServer?.success_count || 0),
      failure_count: Number(oldServer?.failure_count || 0),
      last_success_at: oldServer?.last_success_at || null,
      last_failure_at: oldServer?.last_failure_at || null,
    };
    if (eventType === "connected" || eventType === "heartbeat") {
      update.last_success_at = now;
      if (eventType === "connected") {
        update.success_count = Number(update.success_count) + 1;
      }
    } else if (eventType === "tunnel_verification_failed" || eventType === "connection_failed") {
      update.last_failure_at = now;
      update.failure_count = Number(update.failure_count) + 1;
    }
    await admin.from("art_servers").upsert(update, { onConflict: "server_ref" });
  }

  return json({ ok: true });
});
