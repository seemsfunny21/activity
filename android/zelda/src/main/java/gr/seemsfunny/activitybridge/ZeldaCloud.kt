package gr.seemsfunny.activitybridge

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.health.connect.client.HealthConnectClient
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

// Zelda account/device credentials and daily-step upload.
//
// Storage is intentionally identical to the previous zelda.apk (same
// SharedPreferences file, same entry names, same Android Keystore alias and
// AES-GCM packing), so installing v4.0 over v3.0 keeps the paired device
// and the remembered player session: no re-pairing, no lost progress.
// Only daily aggregate step totals ever leave the phone; sleep, heart rate
// and every other metric stay in the encrypted local history.
object ZeldaCloud {
    private const val BASE = "https://zrbmsziipzabnniqcpav.supabase.co/functions/v1/"
    private const val KEY_ALIAS = "voltes.activity.member.v1"
    private const val PREFS = "activity-cloud-secure"
    private const val DEVICE_TOKEN = "zelda-device-token"
    private const val PLAYER_TOKEN = "zelda-player-session-token"
    private val TOKEN_FORMAT = Regex("^[0-9a-f]{64}$")

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }

    private fun save(context: Context, entry: String, token: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val encrypted = cipher.doFinal(token.toByteArray(Charsets.UTF_8))
        val packed = Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(encrypted, Base64.NO_WRAP)
        check(
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(entry, packed).commit()
        )
    }

    private fun read(context: Context, entry: String): String? {
        val packed = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(entry, null) ?: return null
        return try {
            val parts = packed.split(":", limit = 2)
            require(parts.size == 2)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE, key(),
                GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP))
            )
            String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), Charsets.UTF_8)
                .takeIf { it.matches(TOKEN_FORMAT) }
        } catch (_: Exception) {
            // Remove only the corrupt entry; the other credential survives.
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().remove(entry).commit()
            null
        }
    }

    fun hasDeviceToken(context: Context): Boolean = !read(context, DEVICE_TOKEN).isNullOrBlank()
    fun deviceTokenForWeb(context: Context): String = read(context, DEVICE_TOKEN).orEmpty()
    fun playerTokenForWeb(context: Context): String = read(context, PLAYER_TOKEN).orEmpty()

    fun savePlayerTokenFromWeb(context: Context, token: String) {
        require(token.matches(TOKEN_FORMAT)) { "Μη έγκυρο token παίκτη Zelda." }
        save(context, PLAYER_TOKEN, token)
    }

    fun clearDeviceToken(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(DEVICE_TOKEN).commit()
    }

    fun clearPlayerToken(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(PLAYER_TOKEN).commit()
    }

    // Pairing code created inside the signed-in web game
    // (seemsfunnyactivity://zelda-connect?code=...).
    fun exchangeDevicePairCode(context: Context, code: String) {
        require(code.matches(TOKEN_FORMAT)) { "Ο κωδικός σύνδεσης Zelda δεν είναι έγκυρος." }
        val result = request(
            JSONObject().put("action", "exchangeZeldaDevicePairCode").put("pairCode", code),
            token = null
        )
        val token = result.optString("zeldaDeviceToken")
        require(token.matches(TOKEN_FORMAT)) { "Η σύνδεση Zelda δεν επέστρεψε έγκυρο κλειδί." }
        save(context, DEVICE_TOKEN, token)
    }

    suspend fun syncDailySteps(context: Context, client: HealthConnectClient, days: Long = 7): Int {
        val daily = HealthReader.dailySteps(client, days)
        return syncDailySteps(context, daily)
    }

    fun syncDailySteps(context: Context, daily: JSONArray): Int {
        val token = read(context, DEVICE_TOKEN)
            ?: throw IllegalStateException("Δεν έχει συνδεθεί λογαριασμός Zelda.")
        // Upload zero totals too: the server keeps the monotonic maximum and
        // refreshes synced_at, proving Health Connect was actually read.
        if (daily.length() == 0) throw IllegalStateException("Δεν διαβάστηκαν ημέρες βημάτων.")
        return request(
            JSONObject().put("action", "zeldaDeviceSync").put("days", daily),
            token = token
        ).optInt("saved")
    }

    private fun request(body: JSONObject, token: String?): JSONObject {
        val connection = (URL(BASE + "zelda-account").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15000
            readTimeout = 20000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Cache-Control", "no-store")
            if (token != null) setRequestProperty("Authorization", "Bearer $token")
        }
        try {
            connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            val result = if (text.isBlank()) JSONObject() else JSONObject(text)
            if (code == 401) {
                throw SecurityException(result.optString("error").ifBlank { "Η σύνδεση έληξε. Συνδέσου ξανά." })
            }
            if (code !in 200..299 || result.optBoolean("ok") == false || result.has("error")) {
                throw IllegalStateException(
                    result.optString("error").ifBlank { "Η υπηρεσία δεν απάντησε σωστά ($code)." }
                )
            }
            return result
        } finally {
            connection.disconnect()
        }
    }
}
