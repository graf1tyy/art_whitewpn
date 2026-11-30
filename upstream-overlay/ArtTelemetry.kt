package io.nekohasekai.sfa.artvpn

import android.content.Context
import android.os.Build
import android.util.Log
import io.nekohasekai.sfa.BuildConfig
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.Executors

/**
 * Consent-gated, allow-listed operational telemetry.
 *
 * The app never sends raw logcat, IP addresses, VPN links, hostnames, DNS data,
 * traffic destinations, credentials or hardware identifiers.
 */
object ArtTelemetry {
    private const val TAG = "ART-TELEMETRY"
    private const val PREFS = "art_telemetry"
    private const val KEY_CONSENT = "diagnostics_consent"
    private const val KEY_INSTALLATION_ID = "installation_id"
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "ART-telemetry").apply { isDaemon = true }
    }

    fun getConsent(context: Context): Boolean? {
        val preferences = preferences(context)
        return if (preferences.contains(KEY_CONSENT)) {
            preferences.getBoolean(KEY_CONSENT, false)
        } else {
            null
        }
    }

    fun hasConsent(context: Context): Boolean = getConsent(context) == true

    fun setConsent(context: Context, enabled: Boolean) {
        preferences(context).edit().putBoolean(KEY_CONSENT, enabled).apply()
        if (enabled) report(context, "app_open", "consent_enabled")
    }

    fun report(
        context: Context,
        eventType: String,
        eventCode: String,
        serverTag: String? = null,
    ) {
        val app = context.applicationContext
        if (!hasConsent(app)) return

        val endpoint = BuildConfig.ART_TELEMETRY_ENDPOINT.trim()
        val anonKey = BuildConfig.ART_SUPABASE_ANON_KEY.trim()
        if (!endpoint.startsWith("https://") || !endpoint.endsWith("/functions/v1/art-telemetry") || anonKey.isBlank()) {
            return
        }

        val serverRef = serverTag
            ?.removePrefix("art-")
            ?.takeIf { it.matches(Regex("^[0-9a-f]{16}$")) }

        val payload = JSONObject()
            .put("installation_id", installationId(app))
            .put("event_type", eventType)
            .put("event_code", eventCode)
            .put("app_version", BuildConfig.VERSION_NAME.take(40))
            .put("android_sdk", Build.VERSION.SDK_INT)
            .put("server_ref", serverRef ?: JSONObject.NULL)

        executor.execute {
            var connection: HttpURLConnection? = null
            try {
                connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 3_500
                    readTimeout = 3_500
                    doOutput = true
                    useCaches = false
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    setRequestProperty("Accept", "application/json")
                    setRequestProperty("apikey", anonKey)
                    setRequestProperty("Authorization", "Bearer " + anonKey)
                }
                connection.outputStream.use { output ->
                    output.write(payload.toString().toByteArray(Charsets.UTF_8))
                }
                val status = connection.responseCode
                if (status !in 200..299) {
                    Log.d(TAG, "Telemetry endpoint returned HTTP " + status)
                }
            } catch (error: Exception) {
                // Diagnostics must never delay or interrupt VPN connection handling.
                Log.d(TAG, "Telemetry send skipped: " + error.javaClass.simpleName)
            } finally {
                connection?.disconnect()
            }
        }
    }

    private fun installationId(context: Context): String {
        val preferences = preferences(context)
        val saved = preferences.getString(KEY_INSTALLATION_ID, null)
        if (!saved.isNullOrBlank()) return saved
        val created = UUID.randomUUID().toString()
        preferences.edit().putString(KEY_INSTALLATION_ID, created).apply()
        return created
    }

    private fun preferences(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
