package io.nekohasekai.sfa.artvpn

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.FileProvider
import androidx.core.content.ContextCompat
import io.nekohasekai.sfa.BuildConfig
import io.nekohasekai.sfa.R
import io.nekohasekai.sfa.compose.MainActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

data class ArtReleaseInfo(
    val buildNumber: Int,
    val tag: String,
    val title: String,
    val notes: String,
    val downloadUrl: String,
    val sha256: String,
)

object ArtReleaseUpdater {
    private const val TAG = "ART-UPDATE"
    private const val RELEASES_API = "https://api.github.com/repos/graf1tyy/art_whitewpn/releases?per_page=20"
    private const val PREFS = "art_release_updates"
    private const val KEY_DISMISSED_TAG = "dismissed_tag"
    private const val KEY_NOTIFIED_BUILD = "notified_build"
    private const val NOTIFICATION_CHANNEL = "art_app_updates"
    private const val NOTIFICATION_ID = 235
    private const val MAX_RELEASES_JSON = 2 * 1024 * 1024
    private const val MAX_APK_BYTES = 150L * 1024L * 1024L
    private val buildTagPattern = Regex("(?i)^v?\\d+\\.\\d+\\.\\d+-build\\.(\\d+)$")
    private val sha256Pattern = Regex("^[0-9a-f]{64}$")

    suspend fun findAvailableUpdate(context: Context): ArtReleaseInfo? = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val currentBuild = BuildConfig.ART_RELEASE_NUMBER
        val connection = (URL(RELEASES_API).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8_000
            readTimeout = 12_000
            instanceFollowRedirects = true
            requestMethod = "GET"
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            setRequestProperty("User-Agent", "ART-VPN-Android")
        }
        try {
            check(connection.responseCode == HttpURLConnection.HTTP_OK) {
                "GitHub API вернул HTTP ${connection.responseCode}"
            }
            val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            require(body.toByteArray(Charsets.UTF_8).size <= MAX_RELEASES_JSON) {
                "Ответ GitHub Releases слишком большой"
            }
            val releases = JSONArray(body)
            var newest: ArtReleaseInfo? = null
            for (index in 0 until releases.length()) {
                val release = releases.optJSONObject(index) ?: continue
                if (release.optBoolean("draft", false)) continue
                val tag = release.optString("tag_name").takeIf { it.isNotBlank() } ?: continue
                val buildNumber = buildTagPattern.matchEntire(tag)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: continue
                if (buildNumber <= currentBuild || buildNumber <= (newest?.buildNumber ?: 0)) continue

                val assets = release.optJSONArray("assets") ?: continue
                var apkUrl: String? = null
                var sha256: String? = null
                for (assetIndex in 0 until assets.length()) {
                    val asset = assets.optJSONObject(assetIndex) ?: continue
                    if (asset.optString("name") != "ART-VPN-arm64.apk") continue
                    val candidateUrl = asset.optString("browser_download_url")
                    val parsedUrl = runCatching { URL(candidateUrl) }.getOrNull() ?: continue
                    if (parsedUrl.protocol != "https" || parsedUrl.host != "github.com" ||
                        !parsedUrl.path.startsWith("/graf1tyy/art_whitewpn/releases/download/")) continue
                    val digest = asset.optString("digest").removePrefix("sha256:").lowercase()
                    if (!sha256Pattern.matches(digest)) continue
                    apkUrl = candidateUrl
                    sha256 = digest
                    break
                }
                if (apkUrl == null || sha256 == null) continue
                val title = release.optString("name").takeIf { it.isNotBlank() && it != "null" } ?: tag
                val notes = release.optString("body").take(1_200)
                newest = ArtReleaseInfo(buildNumber, tag, title, notes, apkUrl, sha256)
            }
            val result = newest
            if (result != null &&
                app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getString(KEY_DISMISSED_TAG, null) == result.tag) {
                null
            } else {
                result
            }
        } finally {
            connection.disconnect()
        }
    }

    fun dismiss(context: Context, tag: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_DISMISSED_TAG, tag)
            .apply()
    }

    suspend fun downloadAndVerify(context: Context, release: ArtReleaseInfo): File =
        withContext(Dispatchers.IO) {
            val app = context.applicationContext
            val updatesDir = File(app.cacheDir, "updates").apply { mkdirs() }
            val apkFile = File(updatesDir, "ART-VPN-${release.buildNumber}.apk")
            val tempFile = File(updatesDir, "ART-VPN-${release.buildNumber}.apk.part")
            tempFile.delete()

            val connection = (URL(release.downloadUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = true
                requestMethod = "GET"
                setRequestProperty("Accept", "application/vnd.android.package-archive")
                setRequestProperty("User-Agent", "ART-VPN-Android")
            }
            try {
                check(connection.responseCode == HttpURLConnection.HTTP_OK) {
                    "Не удалось скачать APK: HTTP ${connection.responseCode}"
                }
                check(connection.url.protocol == "https") { "Загрузка обновления без HTTPS запрещена" }
                val contentLength = connection.contentLengthLong
                require(contentLength < 0L || contentLength in 1..MAX_APK_BYTES) { "Некорректный размер APK" }
                val digest = MessageDigest.getInstance("SHA-256")
                var total = 0L
                connection.inputStream.use { input ->
                    FileOutputStream(tempFile).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            total += count
                            require(total <= MAX_APK_BYTES) { "APK превышает допустимый размер" }
                            digest.update(buffer, 0, count)
                            output.write(buffer, 0, count)
                        }
                        output.fd.sync()
                    }
                }
                require(total > 0L && (contentLength < 0L || total == contentLength)) {
                    "APK загрузился не полностью"
                }
                val actualDigest = digest.digest().joinToString("") { "%02x".format(it) }
                require(actualDigest == release.sha256) { "SHA-256 APK не совпадает с релизом GitHub" }

                val archive = app.packageManager.getPackageArchiveInfo(
                    tempFile.absolutePath,
                    signingInfoFlags()
                ) ?: error("GitHub-файл не является корректным APK")
                require(archive.packageName == app.packageName) {
                    "APK относится к другому приложению: ${archive.packageName}"
                }
                val installed = app.packageManager.getPackageInfo(app.packageName, signingInfoFlags())
                val installedCode = installed.appVersionCode()
                val downloadedCode = archive.appVersionCode()
                require(downloadedCode > installedCode) {
                    "Версия APK не новее установленной (код $downloadedCode / $installedCode)"
                }
                require(signaturesMatch(installed, archive)) {
                    "Подпись APK не совпадает с установленной ART VPN"
                }

                apkFile.delete()
                check(tempFile.renameTo(apkFile)) { "Не удалось сохранить скачанный APK" }
                apkFile
            } catch (error: Exception) {
                tempFile.delete()
                throw error
            } finally {
                connection.disconnect()
            }
        }

    fun canInstallPackages(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || context.packageManager.canRequestPackageInstalls()

    fun installPermissionIntent(context: Context): Intent =
        Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun install(context: Context, apkFile: File) {
        require(apkFile.isFile && apkFile.length() > 0L) { "Файл обновления не найден" }
        check(canInstallPackages(context)) { "Разрешите ART VPN устанавливать обновления в настройках Android" }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.cache", apkFile)
        val intent = Intent(Intent.ACTION_INSTALL_PACKAGE).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            putExtra(Intent.EXTRA_RETURN_RESULT, true)
        }
        context.startActivity(intent)
    }

    suspend fun notifyIfAvailable(context: Context, release: ArtReleaseInfo) = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        if (!NotificationManagerCompat.from(app).areNotificationsEnabled()) return@withContext
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(app, android.Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED) return@withContext

        val preferences = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (preferences.getInt(KEY_NOTIFIED_BUILD, 0) >= release.buildNumber) return@withContext

        val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(
                    NOTIFICATION_CHANNEL,
                    "Обновления ART VPN",
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply { description = "Уведомления о новых версиях ART VPN" },
            )
        }

        val openApp = Intent(app, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("artvpn.check_update", true)
        }
        val pendingIntent = PendingIntent.getActivity(
            app,
            release.buildNumber,
            openApp,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(app, NOTIFICATION_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("Доступно обновление ART VPN")
            .setContentText("ART VPN ${release.tag} — нажмите, чтобы установить")
            .setStyle(NotificationCompat.BigTextStyle().bigText("Вышла новая версия ${release.tag}. Откройте ART VPN, чтобы скачать и установить её."))
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        runCatching {
            NotificationManagerCompat.from(app).notify(NOTIFICATION_ID, notification)
            preferences.edit().putInt(KEY_NOTIFIED_BUILD, release.buildNumber).apply()
            Log.i(TAG, "Update notification posted for ${release.tag}")
        }.onFailure {
            Log.w(TAG, "Unable to post release notification: ${it.message}", it)
        }
    }

    @Suppress("DEPRECATION")
    private fun signingInfoFlags(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) PackageManager.GET_SIGNING_CERTIFICATES
        else PackageManager.GET_SIGNATURES

    @Suppress("DEPRECATION")
    private fun PackageInfo.appVersionCode(): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) longVersionCode else versionCode.toLong()

    @Suppress("DEPRECATION")
    private fun signaturesMatch(installed: PackageInfo, downloaded: PackageInfo): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val current = installed.signingInfo?.apkContentsSigners?.map { it.toCharsString() }?.toSet().orEmpty()
            val candidate = downloaded.signingInfo?.apkContentsSigners?.map { it.toCharsString() }?.toSet().orEmpty()
            current.isNotEmpty() && current == candidate
        } else {
            val current = installed.signatures?.map { it.toCharsString() }?.toSet().orEmpty()
            val candidate = downloaded.signatures?.map { it.toCharsString() }?.toSet().orEmpty()
            current.isNotEmpty() && current == candidate
        }
    }
}
