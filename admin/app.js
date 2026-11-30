import { createClient } from "https://cdn.jsdelivr.net/npm/@supabase/supabase-js@2/+esm";

const $ = (id) => document.getElementById(id);
const errorTypes = new Set(["connection_failed", "tunnel_verification_failed"]);
const eventNames = {
  connection_failed: "Не удалось подключиться",
  tunnel_verification_failed: "Туннель не прошёл проверку",
  fatal_crash: "Аварийное завершение",
  connected: "Подключение установлено",
  disconnected: "Отключение",
};
const codeNames = {
  connect_started: "Начало подключения",
  https_verified: "HTTPS подтверждён",
  vpn_stopped_before_verified: "Остановлено до проверки",
  https_timeout: "Тайм-аут HTTPS",
  vpn_stopped: "VPN отключён",
  app_started: "Запуск приложения",
  consent_enabled: "Отправка диагностики включена",
  connected: "Активное подключение",
};
let db = null;
let refreshTimer = null;

function escapeHtml(value) {
  return String(value ?? "").replace(/[&<>"']/g, (char) => ({
    "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;"
  })[char]);
}
function dateValue(value) {
  const date = value ? new Date(value) : null;
  return date && !Number.isNaN(date.getTime()) ? date : null;
}
function formatTime(value) {
  const date = dateValue(value);
  return date ? new Intl.DateTimeFormat("ru-RU", { dateStyle: "short", timeStyle: "medium" }).format(date) : "—";
}
function timeAgo(value) {
  const date = dateValue(value);
  if (!date) return "нет данных";
  const seconds = Math.max(0, Math.floor((Date.now() - date.getTime()) / 1000));
  if (seconds < 60) return seconds + " сек. назад";
  if (seconds < 3600) return Math.floor(seconds / 60) + " мин. назад";
  if (seconds < 86400) return Math.floor(seconds / 3600) + " ч. назад";
  return Math.floor(seconds / 86400) + " дн. назад";
}
function showToast(message) {
  const toast = $("dashboard-error");
  toast.textContent = message;
  toast.classList.remove("hidden");
  window.setTimeout(() => toast.classList.add("hidden"), 6000);
}
function showDashboard() {
  $("login-shell").classList.add("hidden");
  $("dashboard-shell").classList.remove("hidden");
}
function showLogin() {
  $("dashboard-shell").classList.add("hidden");
  $("login-shell").classList.remove("hidden");
}

async function loadDashboard() {
  if (!db) return;
  const { data: allowed, error: authError } = await db.rpc("is_art_admin");
  if (authError || allowed !== true) {
    await db.auth.signOut();
    showLogin();
    $("login-error").textContent = "У этой учётной записи нет доступа к панели.";
    return;
  }

  const results = await Promise.all([
    db.from("art_devices").select("installation_id,app_version,last_seen,is_online,last_server_ref,last_event").order("last_seen", { ascending: false }).limit(2000),
    db.from("art_events").select("id,installation_id,event_type,event_code,server_ref,app_version,created_at").order("created_at", { ascending: false }).limit(1000),
    db.from("art_servers").select("server_ref,last_seen_at,last_success_at,last_failure_at,success_count,failure_count").order("last_seen_at", { ascending: false }).limit(200),
  ]);
  const failed = results.find((result) => result.error);
  if (failed) throw failed.error;
  const devices = results[0].data || [];
  const events = results[1].data || [];
  const servers = results[2].data || [];
  const now = Date.now();
  const dayAgo = now - 24 * 60 * 60 * 1000;
  const weekAgo = now - 7 * 24 * 60 * 60 * 1000;
  const onlineAgo = now - 3 * 60 * 1000;
  const online = devices.filter((device) => device.is_online && dateValue(device.last_seen)?.getTime() > onlineAgo).length;
  const daily = devices.filter((device) => dateValue(device.last_seen)?.getTime() > dayAgo).length;
  const weekly = devices.filter((device) => dateValue(device.last_seen)?.getTime() > weekAgo).length;
  const errors = events.filter((event) => errorTypes.has(event.event_type) && dateValue(event.created_at)?.getTime() > dayAgo).length;

  $("online-count").textContent = online.toLocaleString("ru-RU");
  $("daily-count").textContent = daily.toLocaleString("ru-RU");
  $("weekly-count").textContent = weekly.toLocaleString("ru-RU");
  $("error-count").textContent = errors.toLocaleString("ru-RU");
  $("server-total").textContent = String(servers.length);
  $("device-total").textContent = String(devices.length);
  $("last-updated").textContent = "Обновлено: " + new Intl.DateTimeFormat("ru-RU", { timeStyle: "medium" }).format(new Date());

  renderChart(events, now);
  renderServers(servers);
  renderErrors(events.filter((event) => errorTypes.has(event.event_type)).slice(0, 30));
  renderDevices(devices.slice(0, 30), onlineAgo);
}

function renderChart(events, now) {
  const buckets = Array(24).fill(0);
  for (const event of events) {
    if (!errorTypes.has(event.event_type)) continue;
    const date = dateValue(event.created_at);
    if (!date || now - date.getTime() > 24 * 60 * 60 * 1000) continue;
    const hour = Math.min(23, Math.floor((now - date.getTime()) / (60 * 60 * 1000)));
    buckets[23 - hour]++;
  }
  const max = Math.max(1, ...buckets);
  $("activity-chart").innerHTML = buckets.map((count, index) => {
    const height = Math.max(3, Math.round((count / max) * 145));
    const label = index % 4 === 0 ? (index + 1) + "ч" : "";
    return '<div class="chart-bar" style="height:' + height + 'px" title="' + count + ' ошибок">' +
      (label ? '<span>' + label + '</span>' : "") + '</div>';
  }).join("");
}
function renderServers(servers) {
  const root = $("server-list");
  if (!servers.length) {
    root.innerHTML = '<p class="empty-state">Пока нет подключений с диагностикой.</p>';
    return;
  }
  root.innerHTML = servers.map((server) => {
    const success = dateValue(server.last_success_at);
    const failure = dateValue(server.last_failure_at);
    const lastSeen = dateValue(server.last_seen_at);
    let statusClass = "off";
    let statusText = "Нет свежих данных";
    if (success && (!failure || success > failure)) {
      statusClass = Date.now() - success.getTime() < 15 * 60 * 1000 ? "ok" : "off";
      statusText = statusClass === "ok" ? "Работает" : "Последний успех";
    } else if (failure && (!success || failure >= success)) {
      statusClass = "warn";
      statusText = "Есть сбои";
    }
    const label = "Сервер " + String(server.server_ref).slice(0, 6);
    return '<div class="server-row"><div><div class="server-name">' + label + '</div>' +
      '<div class="server-meta">Успехов: ' + Number(server.success_count || 0) +
      ' · Ошибок: ' + Number(server.failure_count || 0) + ' · ' + timeAgo(lastSeen) + '</div></div>' +
      '<span class="status ' + statusClass + '"><i></i>' + statusText + '</span></div>';
  }).join("");
}
function renderErrors(events) {
  const root = $("errors-table");
  if (!events.length) {
    root.innerHTML = '<tr><td colspan="5" class="empty-state">Ошибок пока нет. Это хороший знак.</td></tr>';
    return;
  }
  root.innerHTML = events.map((event) => '<tr>' +
    '<td class="event-name">' + escapeHtml(eventNames[event.event_type] || event.event_type) + '</td>' +
    '<td><span class="code">' + escapeHtml(codeNames[event.event_code] || event.event_code) + '</span></td>' +
    '<td class="install-id">' + escapeHtml(String(event.installation_id).slice(0, 8)) + '…</td>' +
    '<td>' + escapeHtml(event.app_version || "—") + '</td>' +
    '<td>' + escapeHtml(formatTime(event.created_at)) + '</td></tr>').join("");
}
function renderDevices(devices, onlineAgo) {
  const root = $("devices-table");
  if (!devices.length) {
    root.innerHTML = '<tr><td colspan="5" class="empty-state">Данные появятся после установки версии с телеметрией и согласия пользователя.</td></tr>';
    return;
  }
  root.innerHTML = devices.map((device) => {
    const active = device.is_online && dateValue(device.last_seen)?.getTime() > onlineAgo;
    const server = device.last_server_ref ? "Сервер " + String(device.last_server_ref).slice(0, 6) : "—";
    return '<tr><td><span class="device-state ' + (active ? "online" : "") + '"><i></i>' + (active ? "Онлайн" : "Неактивен") + '</span></td>' +
      '<td class="install-id">' + escapeHtml(String(device.installation_id).slice(0, 8)) + '…</td>' +
      '<td>' + escapeHtml(device.app_version || "—") + '</td><td>' + escapeHtml(timeAgo(device.last_seen)) + '</td>' +
      '<td>' + escapeHtml(server) + '</td></tr>';
  }).join("");
}

async function refresh() {
  $("refresh-button").disabled = true;
  try {
    await loadDashboard();
  } catch (error) {
    showToast("Не удалось обновить данные: " + (error?.message || "ошибка запроса"));
  } finally {
    $("refresh-button").disabled = false;
  }
}
async function start() {
  try {
    const response = await fetch("/api/config", { cache: "no-store" });
    if (!response.ok) throw new Error("Не удалось получить настройки панели");
    const config = await response.json();
    if (!config.configured) {
      $("login-error").textContent = "Backend ещё не подключён. Заверши настройку Supabase по ADMIN_SETUP.md.";
      return;
    }
    db = createClient(config.supabaseUrl, config.anonKey, {
      auth: { persistSession: true, autoRefreshToken: true, detectSessionInUrl: true }
    });
    const { data } = await db.auth.getSession();
    if (data.session) {
      showDashboard();
      await refresh();
      if (!refreshTimer) refreshTimer = window.setInterval(() => refresh(), 30000);
    }
    db.auth.onAuthStateChange((_event, session) => {
      if (session) {
        showDashboard();
        window.setTimeout(() => refresh(), 0);
        if (!refreshTimer) refreshTimer = window.setInterval(() => refresh(), 30000);
      } else {
        if (refreshTimer) window.clearInterval(refreshTimer);
        refreshTimer = null;
        showLogin();
      }
    });
  } catch (error) {
    $("login-error").textContent = error?.message || "Не удалось инициализировать панель.";
  }
}

$("login-form").addEventListener("submit", async (event) => {
  event.preventDefault();
  $("login-error").textContent = "";
  if (!db) {
    $("login-error").textContent = "Подключение к backend ещё не настроено.";
    return;
  }
  const button = $("login-form").querySelector("button");
  button.disabled = true;
  button.textContent = "Входим…";
  const { error } = await db.auth.signInWithPassword({
    email: $("email").value.trim(),
    password: $("password").value
  });
  if (error) $("login-error").textContent = "Не удалось войти. Проверь почту и пароль.";
  button.disabled = false;
  button.textContent = "Войти в панель";
});
$("refresh-button").addEventListener("click", refresh);
$("logout-button").addEventListener("click", async () => { if (db) await db.auth.signOut(); });
start();
