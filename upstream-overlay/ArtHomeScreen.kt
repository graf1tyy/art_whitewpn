package io.nekohasekai.sfa.compose

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import android.os.SystemClock
import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import io.nekohasekai.sfa.constant.Status
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger
import java.io.File
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.nekohasekai.libbox.OutboundGroup
import io.nekohasekai.sfa.artvpn.ArtAutoProfileManager
import io.nekohasekai.sfa.artvpn.ArtReleaseInfo
import io.nekohasekai.sfa.artvpn.ArtReleaseUpdater
import io.nekohasekai.sfa.utils.CommandClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

@Composable
internal fun ArtHomeScreen(
    serviceStatus: Status,
    canConnect: Boolean,
    modifier: Modifier = Modifier,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onRetry: () -> Unit,
) {
    val commandScope = rememberCoroutineScope()
    val serverMonitor = remember(commandScope) { ArtServerMonitor(commandScope) }
    val selectedServerTag by serverMonitor.selectedTag.collectAsState()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val latestServiceStatus by rememberUpdatedState(serviceStatus)
    var appOpenRefreshInProgress by remember { mutableStateOf(false) }
    val groupRevision by serverMonitor.groupRevision.collectAsState()
    val selectedServer = remember(context, selectedServerTag, groupRevision) {
        selectedServerTag?.let { ArtAutoProfileManager.serverDisplayName(context, it) }
    }
    val latestSelectedServerTag by rememberUpdatedState(selectedServerTag)
    val latestSelectedServer by rememberUpdatedState(selectedServer)

    // Refresh a stale pool when the app returns to the foreground, but never
    // reload a live VPN profile merely because the user opened the dashboard.
    DisposableEffect(lifecycleOwner, context) {
        val refreshWhenStopped = {
            if (latestServiceStatus == Status.Stopped && !appOpenRefreshInProgress) {
                appOpenRefreshInProgress = true
                commandScope.launch {
                    try {
                        Log.i("ART-BOOT", "Refreshing server pool before Connect")
                        ArtAutoProfileManager.refreshOnAppOpen(context)
                    } catch (error: Exception) {
                        Log.w("ART-BOOT", "Foreground server refresh failed: ${error.message}", error)
                    } finally {
                        appOpenRefreshInProgress = false
                    }
                }
            }
        }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START) refreshWhenStopped()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            refreshWhenStopped()
        }
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    var availableUpdate by remember { mutableStateOf<ArtReleaseInfo?>(null) }
    var updateCheckInProgress by remember { mutableStateOf(false) }
    var updateCheckMessage by remember { mutableStateOf<String?>(null) }
    var downloadedUpdate by remember { mutableStateOf<File?>(null) }
    var updateDownloading by remember { mutableStateOf(false) }
    var updateError by remember { mutableStateOf<String?>(null) }
    var waitingForInstallPermission by remember { mutableStateOf(false) }
    var installPermissionGranted by remember { mutableStateOf(ArtReleaseUpdater.canInstallPackages(context)) }

    // Check on app start and while the dashboard stays open. WorkManager covers
    // background checks when the app is not visible.
    LaunchedEffect(context) {
        while (true) {
            runCatching { ArtReleaseUpdater.findAvailableUpdate(context) }
                .onSuccess { if (it != null) availableUpdate = it }
                .onFailure { Log.d("ART-UPDATE", "Foreground release check failed: ${it.message}") }
            delay(30L * 60L * 1000L)
        }
    }

    LaunchedEffect(waitingForInstallPermission) {
        if (waitingForInstallPermission) {
            while (!ArtReleaseUpdater.canInstallPackages(context)) delay(700L)
            installPermissionGranted = true
            waitingForInstallPermission = false
        }
    }

    LaunchedEffect(serviceStatus) {
        Log.i("ART-VPN", "VPN service status changed: $serviceStatus")
        if (serviceStatus == Status.Started) serverMonitor.connect() else serverMonitor.disconnect()
    }
    DisposableEffect(serverMonitor) {
        onDispose { serverMonitor.disconnect() }
    }

    var tunnelVerified by remember { mutableStateOf(false) }
    var preparationTimedOut by remember { mutableStateOf(false) }
    var retryCount by remember { mutableIntStateOf(0) }
    var tunnelRetryAvailable by remember { mutableStateOf(false) }

    LaunchedEffect(serviceStatus, canConnect, retryCount) {
        preparationTimedOut = false
        if (serviceStatus == Status.Stopped && !canConnect) {
            delay(45_000L)
            preparationTimedOut = true
        }
    }

    // "Started" only means Android created the VPN interface. Do not call it
    // connected until a real HTTPS 204 response has passed through the tunnel.
    // If the server pool stays unhealthy, refresh it automatically. After that,
    // expose a manual retry instead of leaving the user on an endless spinner.
    LaunchedEffect(serviceStatus, retryCount) {
        tunnelVerified = false
        tunnelRetryAvailable = false
        if (serviceStatus == Status.Started) {
            var failedSince = SystemClock.elapsedRealtime()
            var lastRecoveryAt = 0L
            var lastDiagnosticAt = 0L
            while (true) {
                val httpsVerified = verifyArtTunnel()
                tunnelVerified = httpsVerified
                // A missing display label is not a tunnel failure. Only verified
                // HTTPS traffic should suppress recovery or trigger a reconnect.
                val ready = httpsVerified
                val now = SystemClock.elapsedRealtime()
                if (ready) {
                    failedSince = now
                    lastRecoveryAt = 0L
                    lastDiagnosticAt = 0L
                    tunnelRetryAvailable = false
                } else {
                    val unavailableFor = now - failedSince
                    if (now - lastDiagnosticAt >= 15_000L) {
                        lastDiagnosticAt = now
                        Log.w(
                            "ART-VPN",
                            "Connection not ready: https=$httpsVerified selectedTag=$latestSelectedServerTag " +
                                "serverLabelPresent=${!latestSelectedServer.isNullOrBlank()} elapsedMs=$unavailableFor"
                        )
                    }
                    if (unavailableFor >= 35_000L &&
                        (lastRecoveryAt == 0L || now - lastRecoveryAt >= 90_000L)
                    ) {
                        lastRecoveryAt = now
                        Log.w("ART-VPN", "HTTPS tunnel verification failed for 35s; refreshing and rotating server pool")
                        onRetry()
                    }
                    if (lastRecoveryAt != 0L && now - lastRecoveryAt >= 60_000L) {
                        tunnelRetryAvailable = true
                    }
                }
                delay(if (ready) 12_000L else 1_500L)
            }
        }
    }

    val preparing = appOpenRefreshInProgress ||
        (serviceStatus == Status.Stopped && !canConnect && !preparationTimedOut)
    val starting = serviceStatus == Status.Starting
    val stopping = serviceStatus == Status.Stopping
    val running = serviceStatus == Status.Started
    // Real HTTPS traffic is authoritative; the live server label is presentation only.
    val connected = running && tunnelVerified
    val searching = running && !connected
    val searchRetryAvailable = running && tunnelRetryAvailable
    val busy = preparing || starting || stopping || (searching && !searchRetryAvailable)
    val buttonEnabled = !appOpenRefreshInProgress && (
        (serviceStatus == Status.Stopped && canConnect) ||
            (serviceStatus == Status.Stopped && preparationTimedOut) || running
    )

    val statusText = when {
        appOpenRefreshInProgress -> "Обновляем список серверов"
        preparationTimedOut -> "Не удалось подготовить серверы"
        preparing -> "Подготавливаем серверы"
        starting -> "Запускаем VPN"
        stopping -> "Отключаем VPN"
        connected -> "Подключено · интернет проверен"
        searchRetryAvailable -> "Серверы не отвечают"
        searching -> "Ищем рабочий сервер"
        else -> "Готово к подключению"
    }
    val actionText = when {
        appOpenRefreshInProgress -> "ОБНОВЛЕНИЕ СПИСКА"
        preparationTimedOut || searchRetryAvailable -> "ПОВТОРИТЬ ПОИСК"
        preparing -> "ПОДГОТОВКА"
        starting -> "ПОДКЛЮЧЕНИЕ"
        stopping -> "ОТКЛЮЧЕНИЕ"
        running -> "ОТКЛЮЧИТЬ"
        else -> "ПОДКЛЮЧИТЬ"
    }

    val pulseTransition = rememberInfiniteTransition(label = "art-connect-pulse")
    val pulse by pulseTransition.animateFloat(
        initialValue = 1f,
        targetValue = 1.16f,
        animationSpec = infiniteRepeatable(
            animation = tween(1_350, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "art-pulse",
    )

    Surface(
        modifier = modifier.fillMaxSize(),
        color = Color(0xFF090909),
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = "ART",
                color = Color.White,
                fontSize = 42.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 3.sp,
            )
            Text(
                text = "VPN",
                color = Color(0xFF9A9A9A),
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                letterSpacing = 8.sp,
            )

            Spacer(Modifier.height(44.dp))

            Text(
                text = statusText,
                color = if (connected) Color.White else Color(0xFFB7B7B7),
                fontSize = 17.sp,
                fontWeight = if (connected) FontWeight.SemiBold else FontWeight.Normal,
                textAlign = TextAlign.Center,
            )

            if (connected) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = selectedServer?.let { "Сервер: $it" } ?: "Определяем сервер…",
                    color = Color(0xFF858585),
                    fontSize = 13.sp,
                    textAlign = TextAlign.Center,
                )
            }

            Spacer(Modifier.height(25.dp))

            Box(
                modifier = Modifier.size(252.dp),
                contentAlignment = Alignment.Center,
            ) {
                if (busy) {
                    Box(
                        modifier = Modifier
                            .size(222.dp)
                            .graphicsLayer {
                                scaleX = pulse
                                scaleY = pulse
                                alpha = 1.16f - pulse
                            }
                            .border(1.5.dp, Color.White.copy(alpha = 0.55f), CircleShape),
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .size(222.dp)
                            .border(1.dp, Color.White.copy(alpha = 0.22f), CircleShape),
                    )
                }

                Box(
                    modifier = Modifier
                        .size(188.dp)
                        .clip(CircleShape)
                        .background(Color.White)
                        .semantics(mergeDescendants = true) {
                            contentDescription = when {
                                preparationTimedOut || searchRetryAvailable -> "Retry server search"
                                running -> "Disconnect VPN"
                                else -> "Connect VPN"
                            }
                            role = Role.Button
                        }
                        .clickable(enabled = buttonEnabled) {
                            when {
                                running && searchRetryAvailable -> {
                                    tunnelRetryAvailable = false
                                    retryCount++
                                    onRetry()
                                }
                                running -> onDisconnect()
                                preparationTimedOut -> {
                                    preparationTimedOut = false
                                    retryCount++
                                    onRetry()
                                }
                                else -> onConnect()
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    if (busy) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(58.dp),
                            color = Color.Black,
                            strokeWidth = 4.dp,
                        )
                    } else {
                        Text(
                            text = when {
                            preparationTimedOut || searchRetryAvailable -> "↻"
                            connected -> "ON"
                            else -> "OFF"
                        },
                            color = Color.Black,
                            fontSize = 34.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 2.sp,
                        )
                    }
                }
            }

            Spacer(Modifier.height(24.dp))

            Text(
                text = actionText,
                color = Color.White,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 2.sp,
            )

            Spacer(Modifier.height(12.dp))

            Text(
                text = when {
                    connected -> "Трафик проходит через VPN"
                    preparationTimedOut || searchRetryAvailable -> "Обновить список рабочих серверов"
                    else -> "Автоматический подбор лучшего сервера"
                },
                color = Color(0xFF858585),
                fontSize = 13.sp,
                textAlign = TextAlign.Center,
            )
        }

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
                        commandScope.launch {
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
                            commandScope.launch {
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

private suspend fun verifyArtTunnel(): Boolean = coroutineScope {
    val endpoints = listOf(
        "https://www.gstatic.com/generate_204",
        "https://cp.cloudflare.com/generate_204",
    )
    val result = CompletableDeferred<Boolean>()
    val remaining = AtomicInteger(endpoints.size)
    val jobs = endpoints.map { endpoint ->
        launch(Dispatchers.IO) {
            var connection: HttpURLConnection? = null
            try {
                connection = URL(endpoint).openConnection() as HttpURLConnection
                connection.connectTimeout = 5_000
                connection.readTimeout = 5_000
                connection.requestMethod = "GET"
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.setRequestProperty("Cache-Control", "no-cache")
                connection.setRequestProperty("User-Agent", "ART-VPN-Android/1.0")
                if (connection.responseCode == 204) result.complete(true)
            } catch (_: Exception) {
                // The other independent endpoint may still verify the tunnel.
            } finally {
                connection?.disconnect()
                if (remaining.decrementAndGet() == 0) result.complete(false)
            }
        }
    }
    val verified = withTimeoutOrNull(9_000L) { result.await() } ?: false
    jobs.forEach { it.cancel() }
    verified
}


/** Reads the live selection from sing-box instead of guessing from the profile list. */
private class ArtServerMonitor(scope: CoroutineScope) : CommandClient.Handler {
    private val _selectedTag = MutableStateFlow<String?>(null)
    val selectedTag: StateFlow<String?> = _selectedTag.asStateFlow()
    private val _groupRevision = MutableStateFlow(0)
    val groupRevision: StateFlow<Int> = _groupRevision.asStateFlow()

    private val client = CommandClient(
        scope,
        CommandClient.ConnectionType.Groups,
        this,
    )

    fun connect() = client.connect()

    fun disconnect() {
        client.disconnect()
        _selectedTag.value = null
        _groupRevision.value += 1
    }

    override fun onDisconnected() {
        Log.w("ART-VPN", "Command client disconnected from sing-box group monitor")
        _selectedTag.value = null
        _groupRevision.value += 1
    }

    override fun updateGroups(newGroups: MutableList<OutboundGroup>) {
        val nextTag = newGroups
            .firstOrNull { it.tag == "art-auto" }
            ?.selected
            ?.takeIf { it.startsWith("art-") }
        if (nextTag != _selectedTag.value) {
            Log.i("ART-VPN", "Live urltest selection changed: ${nextTag ?: "none"}")
            _selectedTag.value = nextTag
        }
        // SharedPreferences can be refreshed while the live tag stays the same.
        // Force recomposition so the tag-to-name map is resolved again.
        _groupRevision.value += 1
    }
}
