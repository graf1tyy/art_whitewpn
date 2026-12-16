package io.nekohasekai.sfa.compose

import android.os.SystemClock
import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.OutboundGroup
import io.nekohasekai.sfa.BuildConfig
import io.nekohasekai.sfa.artvpn.ArtAutoProfileManager
import io.nekohasekai.sfa.artvpn.ArtCore
import io.nekohasekai.sfa.artvpn.ArtReleaseInfo
import io.nekohasekai.sfa.artvpn.ArtReleaseUpdater
import io.nekohasekai.sfa.artvpn.ArtTelemetry
import io.nekohasekai.sfa.constant.Status
import io.nekohasekai.sfa.utils.CommandClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

@Composable
internal fun ArtHomeScreen(
    serviceStatus: Status,
    canConnect: Boolean,
    modifier: Modifier = Modifier,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    val monitor = remember(scope) { ArtServerMonitor(scope) }
    val pool by monitor.state.collectAsState()
    val latestPool by rememberUpdatedState(pool)

    var refreshing by remember { mutableStateOf(false) }
    var prepareError by remember { mutableStateOf<String?>(null) }
    var verified by remember { mutableStateOf(false) }
    var stuck by remember { mutableStateOf(false) }
    var exit by remember { mutableStateOf<String?>(null) }
    var showServers by remember { mutableStateOf(false) }
    var directRussian by remember { mutableStateOf(ArtAutoProfileManager.isDirectRussian(context)) }

    fun refresh(force: Boolean, failed: Set<String> = emptySet()) {
        if (refreshing) return
        refreshing = true
        prepareError = null
        scope.launch {
            try {
                ArtAutoProfileManager.installOrRefresh(context, force, failed)
            } catch (error: Exception) {
                Log.w("ART-VPN", "Server refresh failed", error)
                prepareError = error.message ?: "Не удалось загрузить серверы"
            } finally {
                refreshing = false
            }
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START) refresh(force = false)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    DisposableEffect(monitor) { onDispose { monitor.disconnect() } }

    // "Started" only means Android created the TUN. "Connected" is shown only after
    // real HTTPS (including DNS) has passed through it.
    LaunchedEffect(serviceStatus) {
        verified = false
        stuck = false
        exit = null
        if (serviceStatus != Status.Started) {
            monitor.disconnect()
            return@LaunchedEffect
        }
        monitor.connect()
        var failingSince = SystemClock.elapsedRealtime()
        var failures = 0
        var lastTest = failingSince
        var lastRebuild = 0L
        var exitTag: String? = null
        while (true) {
            val ok = verifyTunnel()
            val now = SystemClock.elapsedRealtime()
            val tag = latestPool.activeTag
            if (ok) {
                verified = true
                stuck = false
                failures = 0
                failingSince = now
                if (tag != null) ArtAutoProfileManager.markWorking(context, tag)
                if (exit == null || exitTag != tag) {
                    exit = exitAddress()
                    exitTag = tag
                }
                delay(10_000L)
                continue
            }
            failures++
            // A single lost request on mobile data is not a dead tunnel.
            if (failures >= 2) {
                verified = false
                exit = null
            }
            // Ask sing-box to re-test the pool; it then switches to a live server.
            if (failures >= 2 && now - lastTest >= 8_000L) {
                lastTest = now
                if (ArtAutoProfileManager.pinnedTag(context) != null) {
                    monitor.choose(context, null)
                }
                monitor.testAll()
            }
            if (now - failingSince >= 30_000L) {
                stuck = true
                if (now - lastRebuild >= 90_000L) {
                    lastRebuild = now
                    ArtTelemetry.report(context, "tunnel_verification_failed", "https_timeout", tag)
                    refresh(force = true, failed = latestPool.dead())
                }
            }
            delay(1_000L)
        }
    }

    var telemetryConsent by remember { mutableStateOf(ArtTelemetry.getConsent(context)) }
    // Without a configured server there is nothing to ask consent for.
    val telemetryAvailable = BuildConfig.ART_TELEMETRY_ENDPOINT.isNotBlank()
    var showTelemetrySettings by remember { mutableStateOf(telemetryAvailable && telemetryConsent == null) }
    LaunchedEffect(verified, telemetryConsent) {
        if (verified && telemetryConsent == true) {
            ArtTelemetry.report(context, "connected", "https_verified", latestPool.activeTag)
        }
    }

    var availableUpdate by remember { mutableStateOf<ArtReleaseInfo?>(null) }
    var updateCheckInProgress by remember { mutableStateOf(false) }
    var updateCheckMessage by remember { mutableStateOf<String?>(null) }
    var downloadedUpdate by remember { mutableStateOf<File?>(null) }
    var updateDownloading by remember { mutableStateOf(false) }
    var updateError by remember { mutableStateOf<String?>(null) }
    var waitingForInstallPermission by remember { mutableStateOf(false) }
    var installPermissionGranted by remember { mutableStateOf(ArtReleaseUpdater.canInstallPackages(context)) }
    LaunchedEffect(waitingForInstallPermission) {
        if (waitingForInstallPermission) {
            while (!ArtReleaseUpdater.canInstallPackages(context)) delay(700L)
            installPermissionGranted = true
            waitingForInstallPermission = false
        }
    }

    val stopped = serviceStatus == Status.Stopped
    val running = serviceStatus == Status.Started
    val connected = running && verified
    val preparing = stopped && !canConnect
    val busy = serviceStatus == Status.Starting || serviceStatus == Status.Stopping ||
        (preparing && prepareError == null)
    val retry = (preparing && prepareError != null && !refreshing)

    val statusText = when {
        retry -> "Не удалось подготовить серверы"
        preparing -> "Подготавливаем серверы"
        serviceStatus == Status.Starting -> "Запускаем VPN"
        serviceStatus == Status.Stopping -> "Отключаем VPN"
        connected -> "Подключено · интернет проверен"
        running && stuck -> "Ищем другие серверы"
        running -> "Проверяем соединение"
        else -> "Готово к подключению"
    }
    // While running the button always disconnects, even if no server answers yet.
    val buttonEnabled = retry || running || (stopped && canConnect)

    Surface(modifier = modifier.fillMaxSize(), color = Color(0xFF090909)) {
        Box(modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier.fillMaxSize().padding(horizontal = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Text("ART", color = Color.White, fontSize = 42.sp, fontWeight = FontWeight.Bold, letterSpacing = 3.sp)
                Text("VPN", color = Color(0xFF9A9A9A), fontSize = 13.sp, letterSpacing = 8.sp)
                Spacer(Modifier.height(36.dp))
                Text(
                    statusText,
                    color = if (connected) Color.White else Color(0xFFB7B7B7),
                    fontSize = 17.sp,
                    fontWeight = if (connected) FontWeight.SemiBold else FontWeight.Normal,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(6.dp))
                val server = pool.activeTag?.let { ArtAutoProfileManager.serverDisplayName(context, it) }
                Text(
                    if (connected) server?.let { "Сервер: $it" } ?: "Определяем сервер…" else " ",
                    color = Color(0xFF858585),
                    fontSize = 13.sp,
                    textAlign = TextAlign.Center,
                )
                Text(
                    if (connected) exit ?: " " else " ",
                    color = Color(0xFF858585),
                    fontSize = 13.sp,
                )
                Spacer(Modifier.height(28.dp))
                Box(
                    modifier = Modifier
                        .size(188.dp)
                        .clip(CircleShape)
                        .background(if (connected) Color.White else Color(0xFF1B1B1B))
                        .border(1.5.dp, Color.White.copy(alpha = if (buttonEnabled) 0.7f else 0.2f), CircleShape)
                        .semantics(mergeDescendants = true) {
                            contentDescription = when {
                                retry -> "Retry server search"
                                running -> "Disconnect VPN"
                                else -> "Connect VPN"
                            }
                            role = Role.Button
                        }
                        .clickable(enabled = buttonEnabled) {
                            when {
                                retry -> refresh(force = true)
                                running -> onDisconnect()
                                else -> onConnect()
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    if (busy || (running && !verified)) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(150.dp),
                            color = Color.White,
                            strokeWidth = 2.dp,
                        )
                    }
                    Text(
                        text = when {
                            retry -> "↻"
                            connected -> "ON"
                            running -> "СТОП"
                            else -> "OFF"
                        },
                        color = if (connected) Color.Black else Color.White,
                        fontSize = 30.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
                Spacer(Modifier.height(24.dp))
                if (running) {
                    TextButton(onClick = { showServers = true }) { Text("Выбрать сервер", color = Color.White) }
                }
                if (running && stuck) {
                    TextButton(
                        enabled = !refreshing,
                        onClick = { refresh(force = true, failed = latestPool.dead()) },
                        modifier = Modifier.semantics { contentDescription = "Retry server search" },
                    ) { Text("Найти другие серверы", color = Color.White) }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Российские сайты напрямую", color = Color(0xFF9A9A9A), fontSize = 13.sp)
                    Switch(
                        checked = directRussian,
                        onCheckedChange = { enabled ->
                            directRussian = enabled
                            scope.launch {
                                runCatching { ArtAutoProfileManager.setDirectRussian(context, enabled) }
                                    .onFailure { Log.w("ART-VPN", "Unable to apply routing setting", it) }
                            }
                        },
                    )
                }
                prepareError?.let { Text(it, color = Color(0xFFFF8A80), fontSize = 12.sp, textAlign = TextAlign.Center) }
                if (telemetryAvailable) {
                    Text(
                        "Диагностика · настройки",
                        modifier = Modifier.padding(top = 8.dp).clickable { showTelemetrySettings = true },
                        color = Color(0xFF666666),
                        fontSize = 11.sp,
                    )
                }
            }

            Text(
                "by art.",
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp),
                color = Color(0xFF555555),
                fontSize = 11.sp,
            )

            // Small manual update check in the top-right corner.
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 14.dp, end = 14.dp)
                    .size(42.dp)
                    .clip(CircleShape)
                    .background(Color(0xFF191919))
                    .border(1.dp, Color(0xFF454545), CircleShape)
                    .semantics(mergeDescendants = true) {
                        contentDescription = "Check for updates"
                        role = Role.Button
                    }
                    .clickable(enabled = !updateCheckInProgress) {
                        if (!updateCheckInProgress) {
                            updateCheckInProgress = true
                            updateCheckMessage = null
                            scope.launch {
                                try {
                                    val release = ArtReleaseUpdater.findAvailableUpdate(context)
                                    if (release != null) {
                                        availableUpdate = release
                                    } else {
                                        updateCheckMessage = "Обновлений нет. Установлена последняя версия ART VPN."
                                    }
                                } catch (error: Exception) {
                                    Log.w("ART-UPDATE", "Manual update check failed: ${error.message}", error)
                                    updateCheckMessage = "Не удалось проверить обновления. ${error.message ?: "Проверь интернет."}"
                                } finally {
                                    updateCheckInProgress = false
                                }
                            }
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                if (updateCheckInProgress) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(17.dp),
                        color = Color.White,
                        strokeWidth = 2.dp,
                    )
                } else {
                    Text(
                        text = "↻",
                        color = Color.White,
                        fontSize = 21.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
        }
    }

    if (showServers) {
        AlertDialog(
            onDismissRequest = { showServers = false },
            title = { Text("Серверы") },
            text = {
                val alive = pool.delays.filter { it.value > 0 }.entries.sortedBy { it.value }
                LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp)) {
                    item {
                        Text(
                            "Авто — самый быстрый из рабочих",
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.fillMaxWidth().clickable {
                                monitor.choose(context, null)
                                showServers = false
                            }.padding(vertical = 12.dp),
                        )
                    }
                    items(alive, key = { it.key }) { (tag, ms) ->
                        val name = ArtAutoProfileManager.serverDisplayName(context, tag) ?: tag
                        Text(
                            (if (tag == pool.activeTag) "● " else "") + "$name · $ms мс",
                            modifier = Modifier.fillMaxWidth().clickable {
                                monitor.choose(context, tag)
                                showServers = false
                            }.padding(vertical = 10.dp),
                        )
                    }
                    if (alive.isEmpty()) item { Text("Пока ни один сервер не ответил") }
                }
            },
            confirmButton = { TextButton(onClick = { monitor.testAll() }) { Text("Проверить заново") } },
            dismissButton = { TextButton(onClick = { showServers = false }) { Text("Закрыть") } },
        )
    }

    if (showTelemetrySettings) {
        AlertDialog(
            onDismissRequest = { showTelemetrySettings = false },
            title = { Text("Анонимная диагностика ART VPN") },
            text = {
                Text(
                    "Можно отправлять обезличенные технические события: версию приложения, этап подключения, код ошибки и короткий отпечаток сервера. " +
                        "IP-адреса, сайты, DNS-запросы, содержимое трафика, VLESS-ссылки и полные системные логи не собираются. " +
                        "Решение можно изменить в любой момент здесь же.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    ArtTelemetry.setConsent(context, true)
                    telemetryConsent = true
                    showTelemetrySettings = false
                }) { Text("Разрешить отправку") }
            },
            dismissButton = {
                TextButton(onClick = {
                    ArtTelemetry.setConsent(context, false)
                    telemetryConsent = false
                    showTelemetrySettings = false
                }) { Text("Не отправлять") }
            },
        )
    }

    updateCheckMessage?.let { message ->
        AlertDialog(
            onDismissRequest = { updateCheckMessage = null },
            title = { Text("Проверка обновлений") },
            text = { Text(message) },
            confirmButton = {
                TextButton(onClick = { updateCheckMessage = null }) {
                    Text("Понятно")
                }
            },
        )
    }

    availableUpdate?.let { release ->
        AlertDialog(
            onDismissRequest = {
                ArtReleaseUpdater.dismiss(context, release.tag)
                availableUpdate = null
                waitingForInstallPermission = false
            },
            title = { Text("Доступно обновление ART VPN") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(release.title, color = Color.White, fontWeight = FontWeight.SemiBold)
                    Text("Новая версия: ${release.tag}", color = Color(0xFFB7B7B7))
                    if (release.notes.isNotBlank()) {
                        Text(release.notes.take(700), color = Color(0xFFB7B7B7))
                    }
                    if (updateDownloading) {
                        androidx.compose.foundation.layout.Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                color = Color.White,
                                strokeWidth = 2.dp,
                            )
                            Text("Скачиваем и проверяем APK…", color = Color.White)
                        }
                    }
                    if (downloadedUpdate != null && !installPermissionGranted) {
                        Text(
                            "APK скачан и проверен. Разреши ART VPN устанавливать приложения в настройках Android.",
                            color = Color(0xFFB7B7B7),
                        )
                    }
                    updateError?.let { Text(it, color = Color(0xFFFF8A80)) }
                    Text(
                        "Перед установкой Android покажет системное подтверждение.",
                        color = Color(0xFF858585),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !updateDownloading,
                    onClick = {
                        val stagedApk = downloadedUpdate
                        if (stagedApk != null) {
                            if (ArtReleaseUpdater.canInstallPackages(context)) {
                                runCatching { ArtReleaseUpdater.install(context, stagedApk) }
                                    .onFailure { updateError = it.message ?: "Не удалось открыть установщик Android" }
                            } else {
                                waitingForInstallPermission = true
                                runCatching {
                                    context.startActivity(ArtReleaseUpdater.installPermissionIntent(context))
                                }.onFailure {
                                    updateError = it.message ?: "Не удалось открыть настройки установки"
                                    waitingForInstallPermission = false
                                }
                            }
                        } else {
                            updateDownloading = true
                            updateError = null
                            scope.launch {
                                try {
                                    val file = ArtReleaseUpdater.downloadAndVerify(context, release)
                                    downloadedUpdate = file
                                    installPermissionGranted = ArtReleaseUpdater.canInstallPackages(context)
                                    if (installPermissionGranted) {
                                        ArtReleaseUpdater.install(context, file)
                                    } else {
                                        waitingForInstallPermission = true
                                        context.startActivity(ArtReleaseUpdater.installPermissionIntent(context))
                                    }
                                } catch (error: Exception) {
                                    updateError = error.message ?: "Не удалось подготовить обновление"
                                } finally {
                                    updateDownloading = false
                                }
                            }
                        }
                    },
                ) {
                    Text(
                        when {
                            updateDownloading -> "Скачиваем…"
                            downloadedUpdate != null && installPermissionGranted -> "Установить обновление"
                            downloadedUpdate != null -> "Разрешить установку"
                            else -> "Скачать и установить"
                        },
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        ArtReleaseUpdater.dismiss(context, release.tag)
                        availableUpdate = null
                        waitingForInstallPermission = false
                    },
                    enabled = !updateDownloading,
                ) { Text("Позже") }
            },
        )
    }
}

private fun get(address: String): HttpURLConnection =
    (URL(address).openConnection() as HttpURLConnection).apply {
        connectTimeout = 3_500
        readTimeout = 3_500
        instanceFollowRedirects = false
        useCaches = false
        setRequestProperty("Connection", "close")
        setRequestProperty("User-Agent", "ART-VPN-Android/1.0")
    }

private suspend fun verifyTunnel(): Boolean = withContext(Dispatchers.IO) {
    listOf(ArtCore.HEALTH_URL, "https://cp.cloudflare.com/generate_204").any { address ->
        runCatching {
            val connection = get(address)
            try {
                connection.responseCode == 204
            } finally {
                connection.disconnect()
            }
        }.getOrDefault(false)
    }
}

/** The address websites now see, e.g. "IP 1.2.3.4 · Германия". */
private suspend fun exitAddress(): String? = withContext(Dispatchers.IO) {
    runCatching {
        val connection = get("https://www.cloudflare.com/cdn-cgi/trace")
        val fields = try {
            connection.inputStream.bufferedReader().readLines().associate {
                it.substringBefore('=') to it.substringAfter('=')
            }
        } finally {
            connection.disconnect()
        }
        fields["ip"]?.let { ip -> "IP $ip" + fields["loc"]?.let { " · ${ArtCore.countryName(it)}" }.orEmpty() }
    }.getOrNull()
}

private data class PoolState(
    val activeTag: String? = null,
    /** Server tag to last HTTPS delay in ms; 0 means the check failed or has not run. */
    val delays: Map<String, Int> = emptyMap(),
) {
    /** Failed servers, only meaningful when at least one check has finished. */
    fun dead(): Set<String> = delays.filter { it.value <= 0 }.keys
}

/** Live view of the sing-box groups, plus the two commands the screen needs. */
private class ArtServerMonitor(private val scope: CoroutineScope) : CommandClient.Handler {
    val state = MutableStateFlow(PoolState())
    private val client = CommandClient(scope, CommandClient.ConnectionType.Groups, this)

    fun connect() = client.connect()

    fun disconnect() {
        client.disconnect()
        state.value = PoolState()
    }

    fun testAll() {
        scope.launch(Dispatchers.IO) {
            runCatching { Libbox.newStandaloneCommandClient().urlTest(ArtCore.AUTO_TAG) }
                .onFailure { Log.w("ART-VPN", "URL test failed", it) }
        }
    }

    /** null returns to automatic selection. */
    fun choose(context: android.content.Context, tag: String?) {
        ArtAutoProfileManager.setPinnedTag(context, tag)
        scope.launch(Dispatchers.IO) {
            runCatching {
                Libbox.newStandaloneCommandClient().selectOutbound(ArtCore.SELECT_TAG, tag ?: ArtCore.AUTO_TAG)
            }.onFailure { Log.w("ART-VPN", "Unable to select server", it) }
        }
    }

    override fun onDisconnected() {
        state.value = PoolState()
    }

    override fun updateGroups(newGroups: MutableList<OutboundGroup>) {
        val auto = newGroups.firstOrNull { it.tag == ArtCore.AUTO_TAG } ?: return
        val choice = newGroups.firstOrNull { it.tag == ArtCore.SELECT_TAG }?.selected
        val delays = LinkedHashMap<String, Int>()
        val iterator = auto.items
        while (iterator.hasNext()) {
            val item = iterator.next()
            delays[item.tag] = item.urlTestDelay
        }
        val active = if (choice == null || choice == ArtCore.AUTO_TAG) auto.selected else choice
        state.value = PoolState(active.takeIf { it.startsWith("art-") }, delays)
    }
}
