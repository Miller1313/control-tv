package com.miller.controltv

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/** Firebase project used for licences. Empty = licensing turned off. */
object LicenseConfig {
    const val API_KEY = "AIzaSyD7GDz7729LDYDGkoSmNdhL2zTtfK2Fswk"
    const val PROJECT_ID = "control-tv-adc04"

    /** SHA-256 of the certificate the official APK is signed with. */
    const val SIGNATURE = "22788D04BDD4392C04194BAC031710E66A50477BD2F7BE6BA28C65A01807D796"

    val enabled: Boolean get() = API_KEY.isNotEmpty() && PROJECT_ID.isNotEmpty()

    /** Days the app keeps working without internet after the last successful check. */
    const val OFFLINE_DAYS = 3
}

sealed class LicenseState {
    /** Licence valid; [expiresAt] is 0 for lifetime licences. */
    data class Ok(val expiresAt: Long, val client: String) : LicenseState()
    object NoCode : LicenseState()
    object Invalid : LicenseState()
    object Pending : LicenseState()
    object DeviceBlocked : LicenseState()
    object LicenseBlocked : LicenseState()
    data class Expired(val expiredAt: Long) : LicenseState()
    object Tampered : LicenseState()
    data class Offline(val message: String) : LicenseState()
}

/** Contact data the admin sets in the panel (settings/public). */
data class SupportInfo(val whatsapp: String, val message: String)

/**
 * Talks to Firebase over its REST APIs (Auth + Firestore). Every call blocks:
 * run them off the main thread.
 */
class LicenseClient(private val context: Context) {

    private val prefs = context.getSharedPreferences("license", Context.MODE_PRIVATE)
    private val base get() =
        "https://firestore.googleapis.com/v1/projects/${LicenseConfig.PROJECT_ID}/databases/(default)/documents"

    var code: String?
        get() = prefs.getString("code", null)
        set(v) { prefs.edit().putString("code", v).apply() }

    private var serverTime = 0L

    // ------------------------------------------------------------- integrity

    /** False when the APK was re-signed (modified copy). */
    @Suppress("DEPRECATION")
    @SuppressLint("PackageManagerGetSignatures")
    fun signatureOk(): Boolean {
        return try {
            val pm = context.packageManager
            val certs = if (Build.VERSION.SDK_INT >= 28) {
                val info = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
                info.signingInfo?.apkContentsSigners?.map { it.toByteArray() } ?: emptyList()
            } else {
                pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES).signatures?.map { it.toByteArray() }
                    ?: emptyList()
            }
            certs.any { sha256(it) == LicenseConfig.SIGNATURE }
        } catch (_: Exception) {
            false
        }
    }

    private fun sha256(b: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02X".format(it) }

    // ------------------------------------------------------------- auth

    private fun http(
        url: String, method: String, body: String? = null,
        token: String? = null, contentType: String = "application/json"
    ): Pair<Int, String> {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 10000
        conn.readTimeout = 10000
        if (token != null) conn.setRequestProperty("Authorization", "Bearer $token")
        if (body != null) {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", contentType)
            conn.outputStream.use { it.write(body.toByteArray()) }
        }
        try {
            val code = conn.responseCode
            val date = conn.getHeaderFieldDate("Date", 0L)
            if (date > 0) serverTime = date
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
            return Pair(code, text)
        } finally {
            conn.disconnect()
        }
    }

    /** Anonymous Firebase user tied to this installation; returns (uid, idToken). */
    private fun auth(): Pair<String, String> {
        val uid = prefs.getString("uid", null)
        val refresh = prefs.getString("refresh", null)
        val idToken = prefs.getString("idToken", null)
        val exp = prefs.getLong("idTokenExp", 0)
        if (uid != null && idToken != null && System.currentTimeMillis() < exp - 60_000) return Pair(uid, idToken)
        if (uid != null && refresh != null) {
            val (c, t) = http(
                "https://securetoken.googleapis.com/v1/token?key=${LicenseConfig.API_KEY}", "POST",
                "grant_type=refresh_token&refresh_token=" + URLEncoder.encode(refresh, "UTF-8"),
                contentType = "application/x-www-form-urlencoded"
            )
            if (c == 200) {
                val j = JSONObject(t)
                save(j.getString("user_id"), j.getString("id_token"), j.getString("refresh_token"), j.optString("expires_in", "3600"))
                return Pair(j.getString("user_id"), j.getString("id_token"))
            }
        }
        val (c, t) = http(
            "https://identitytoolkit.googleapis.com/v1/accounts:signUp?key=${LicenseConfig.API_KEY}", "POST",
            "{\"returnSecureToken\":true}"
        )
        if (c != 200) throw IOException("No se pudo iniciar sesión ($c)")
        val j = JSONObject(t)
        save(j.getString("localId"), j.getString("idToken"), j.getString("refreshToken"), j.optString("expiresIn", "3600"))
        return Pair(j.getString("localId"), j.getString("idToken"))
    }

    private fun save(uid: String, idToken: String, refresh: String, expiresIn: String) {
        prefs.edit()
            .putString("uid", uid)
            .putString("idToken", idToken)
            .putString("refresh", refresh)
            .putLong("idTokenExp", System.currentTimeMillis() + (expiresIn.toLongOrNull() ?: 3600L) * 1000)
            .apply()
    }

    // ------------------------------------------------------------- firestore helpers

    private fun str(fields: JSONObject?, name: String): String =
        fields?.optJSONObject(name)?.optString("stringValue", "") ?: ""

    private fun timestamp(fields: JSONObject?, name: String): Long {
        val v = fields?.optJSONObject(name)?.optString("timestampValue", "") ?: ""
        if (v.isEmpty()) return 0
        return try {
            val clean = v.replace(Regex("\\.\\d+"), "").replace("Z", "+0000")
            val f = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US)
            f.parse(clean)?.time ?: 0
        } catch (_: Exception) {
            0
        }
    }

    private fun nowIso(): String {
        val f = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        f.timeZone = TimeZone.getTimeZone("UTC")
        return f.format(System.currentTimeMillis())
    }

    private fun deviceFields(includeStatus: Boolean): JSONObject {
        val fields = JSONObject()
        fun s(k: String, v: String) = fields.put(k, JSONObject().put("stringValue", v))
        fun t(k: String) = fields.put(k, JSONObject().put("timestampValue", nowIso()))
        if (includeStatus) {
            s("status", "pending")
            t("createdAt")
        }
        s("model", Build.MODEL ?: "Android")
        s("brand", Build.MANUFACTURER ?: "")
        s("android", Build.VERSION.RELEASE ?: "")
        s("appVersion", appVersion())
        @SuppressLint("HardwareIds")
        val hw = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID) ?: ""
        s("hw", hw)
        t("lastSeen")
        return fields
    }

    private fun appVersion(): String = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: ""
    } catch (_: Exception) {
        ""
    }

    // ------------------------------------------------------------- public API

    fun support(): SupportInfo? {
        if (!LicenseConfig.enabled) return null
        return try {
            val (_, token) = auth()
            val (c, t) = http("$base/settings/public", "GET", token = token)
            if (c != 200) return null
            val f = JSONObject(t).optJSONObject("fields")
            SupportInfo(str(f, "whatsapp"), str(f, "message"))
        } catch (_: Exception) {
            null
        }
    }

    /** Full online check. Falls back to the offline grace period when there is no internet. */
    fun check(): LicenseState {
        if (!signatureOk()) return LicenseState.Tampered
        if (!LicenseConfig.enabled) return LicenseState.Ok(0, "")
        val c = code ?: return LicenseState.NoCode
        return try {
            val state = checkOnline(c)
            if (state is LicenseState.Ok) {
                prefs.edit()
                    .putLong("lastOk", if (serverTime > 0) serverTime else System.currentTimeMillis())
                    .putLong("expiresAt", state.expiresAt)
                    .putString("client", state.client)
                    .apply()
            } else {
                prefs.edit().remove("lastOk").apply()
            }
            state
        } catch (e: IOException) {
            offline()
        } catch (e: Exception) {
            offline()
        }
    }

    private fun offline(): LicenseState {
        val lastOk = prefs.getLong("lastOk", 0)
        val exp = prefs.getLong("expiresAt", 0)
        val now = System.currentTimeMillis()
        if (lastOk > 0 && now - lastOk < LicenseConfig.OFFLINE_DAYS * 86_400_000L && (exp == 0L || now < exp)) {
            return LicenseState.Ok(exp, prefs.getString("client", "") ?: "")
        }
        return LicenseState.Offline("Conéctate a internet para verificar tu licencia.")
    }

    private fun checkOnline(code: String): LicenseState {
        val (uid, token) = auth()
        val (lc, lt) = http("$base/licenses/${enc(code)}", "GET", token = token)
        if (lc == 404 || lc == 403) return LicenseState.Invalid
        if (lc != 200) throw IOException("Servidor respondió $lc")
        val lf = JSONObject(lt).optJSONObject("fields")
        if (str(lf, "status") == "blocked") return LicenseState.LicenseBlocked
        val type = str(lf, "type")
        val expiresAt = if (type == "lifetime") 0L else timestamp(lf, "expiresAt")
        val now = if (serverTime > 0) serverTime else System.currentTimeMillis()
        if (expiresAt in 1 until now) return LicenseState.Expired(expiresAt)

        val devUrl = "$base/licenses/${enc(code)}/devices/$uid"
        val (dc, dt) = http(devUrl, "GET", token = token)
        if (dc == 404) {
            val body = JSONObject().put("fields", deviceFields(true)).toString()
            val (cc, _) = http("$base/licenses/${enc(code)}/devices?documentId=$uid", "POST", body, token)
            if (cc !in 200..299) throw IOException("No se pudo registrar el dispositivo ($cc)")
            return LicenseState.Pending
        }
        if (dc != 200) throw IOException("Servidor respondió $dc")
        val df = JSONObject(dt).optJSONObject("fields")
        // Keep "last seen" fresh for the panel
        try {
            val mask = listOf("lastSeen", "appVersion", "model", "brand", "android", "hw")
                .joinToString("&") { "updateMask.fieldPaths=$it" }
            http("$devUrl?$mask", "PATCH", JSONObject().put("fields", deviceFields(false)).toString(), token)
        } catch (_: Exception) {
        }
        return when (str(df, "status")) {
            "approved" -> LicenseState.Ok(expiresAt, str(lf, "client"))
            "blocked" -> LicenseState.DeviceBlocked
            else -> LicenseState.Pending
        }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    /** Normalises what the user types: "abcd 1234-efgh" → "ABCD-1234-EFGH". */
    fun normalise(raw: String): String {
        val clean = raw.uppercase().filter { it.isLetterOrDigit() }
        return clean.chunked(4).joinToString("-")
    }

    /** Removes the saved code (the anonymous identity is kept). */
    fun forget() {
        prefs.edit().remove("code").remove("lastOk").remove("expiresAt").remove("client").apply()
    }

    val lastExpiresAt: Long get() = prefs.getLong("expiresAt", 0)
}
