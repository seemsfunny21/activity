package gr.seemsfunny.activitybridge

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.health.connect.client.HealthConnectClient
import org.json.JSONObject
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

object ActivityCloud {
    private const val BASE = "https://zrbmsziipzabnniqcpav.supabase.co/functions/v1/"
    private const val KEY_ALIAS = "voltes.activity.member.v1"
    private const val PREFS = "activity-cloud-secure"
    private const val TOKEN = "member-token"
    private const val ZELDA_DEVICE_TOKEN = "zelda-device-token"
    private const val ZELDA_PLAYER_TOKEN = "zelda-player-session-token"

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .build())
        return generator.generateKey()
    }

    private fun saveToken(context: Context, token: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val encrypted = cipher.doFinal(token.toByteArray(Charsets.UTF_8))
        val packed = Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(encrypted, Base64.NO_WRAP)
        check(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(TOKEN, packed).commit())
    }


    private fun saveZeldaDeviceToken(context: Context, token: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val encrypted = cipher.doFinal(token.toByteArray(Charsets.UTF_8))
        val packed = Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(encrypted, Base64.NO_WRAP)
        check(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(ZELDA_DEVICE_TOKEN, packed).commit())
    }
    private fun readZeldaDeviceToken(context: Context): String? {
        val packed = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(ZELDA_DEVICE_TOKEN, null) ?: return null
        return try {
            val parts = packed.split(":", limit = 2); require(parts.size == 2)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)))
            String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), Charsets.UTF_8)
        } catch (_: Exception) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(ZELDA_DEVICE_TOKEN).apply(); null
        }
    }
    fun hasZeldaDeviceToken(context: Context): Boolean = !readZeldaDeviceToken(context).isNullOrBlank()
    fun getZeldaDeviceTokenForWeb(context: Context): String = readZeldaDeviceToken(context).orEmpty()

    // The player session and the paired-device credential are different
    // capabilities. Keep them in separate encrypted preference entries.
    fun saveZeldaPlayerTokenFromWeb(context: Context, token: String) {
        require(token.matches(Regex("^[0-9a-f]{64}$"))) { "Μη έγκυρο token παίκτη Zelda." }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val encrypted = cipher.doFinal(token.toByteArray(Charsets.UTF_8))
        val packed = Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(encrypted, Base64.NO_WRAP)
        check(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(ZELDA_PLAYER_TOKEN, packed).commit())
    }

    fun getZeldaPlayerTokenForWeb(context: Context): String {
        val packed = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(ZELDA_PLAYER_TOKEN, null) ?: return ""
        return try {
            val parts = packed.split(":", limit = 2)
            require(parts.size == 2)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(),
                GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)))
            String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), Charsets.UTF_8)
                .takeIf { it.matches(Regex("^[0-9a-f]{64}$")) }.orEmpty()
        } catch (_: Exception) {
            // Preserve unrelated device and Voltes credentials; remove only
            // the corrupt player-session entry.
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .remove(ZELDA_PLAYER_TOKEN).commit()
            ""
        }
    }

    fun clearZeldaPlayerTokenFromWeb(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(ZELDA_PLAYER_TOKEN).commit()
    }
    fun exchangeZeldaDevicePairCode(context: Context, code: String): String {
        require(code.matches(Regex("^[0-9a-f]{64}$"))) { "Ο κωδικός σύνδεσης Zelda δεν είναι έγκυρος." }
        val result = request("zelda-account", JSONObject().put("action", "exchangeZeldaDevicePairCode").put("pairCode", code))
        val token = result.optString("zeldaDeviceToken")
        require(token.matches(Regex("^[0-9a-f]{64}$"))) { "Η σύνδεση Zelda δεν επέστρεψε έγκυρο κλειδί." }
        saveZeldaDeviceToken(context, token)
        return "Zelda Traveler"
    }
    suspend fun syncZeldaDailySteps(context: Context, client: HealthConnectClient, days: Long = 7): Int {
        val token = readZeldaDeviceToken(context) ?: throw IllegalStateException("Δεν έχει συνδεθεί λογαριασμός Zelda στο Activity.")
        val daily = HealthReader.dailySteps(client, days)
        val totalWatchSteps = (0 until daily.length()).sumOf { daily.optJSONObject(it)?.optLong("steps") ?: 0L }
        if (daily.length() == 0 || totalWatchSteps <= 0L) throw IllegalStateException("Δεν βρέθηκαν βήματα στο Health Connect. Συγχρόνισε τις πηγές σου και δοκίμασε ξανά.")
        return request("zelda-account", JSONObject().put("action", "zeldaDeviceSync").put("days", daily), token).optInt("saved")
    }

    fun clearToken(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(TOKEN).apply()
    }

    fun hasToken(context: Context): Boolean = !readToken(context).isNullOrBlank()

    fun logout(context: Context) {
        val token = readToken(context)
        try {
            if (token != null) {
                request("member-accounts", JSONObject()
                    .put("action", "logout").put("memberToken", token))
            }
        } finally {
            clearToken(context)
        }
    }

    private fun readToken(context: Context): String? {
        val packed = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(TOKEN, null) ?: return null
        return try {
            val parts = packed.split(":", limit = 2)
            require(parts.size == 2)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)))
            String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), Charsets.UTF_8)
        } catch (_: Exception) {
            clearToken(context)
            null
        }
    }

    private fun request(path: String, body: JSONObject, token: String? = null): JSONObject {
        val connection = (URL(BASE + path).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15000
            readTimeout = 20000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Cache-Control", "no-store")
            if (token != null) setRequestProperty("Authorization", "Bearer " + token)
        }
        try {
            connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            val result = if (text.isBlank()) JSONObject() else JSONObject(text)
            if (code == 401) throw SecurityException(result.optString("error").ifBlank { "Η σύνδεση έληξε. Συνδέσου ξανά." })
            if (code !in 200..299 || result.optBoolean("ok") == false || result.has("error")) {
                throw IllegalStateException(result.optString("error").ifBlank { "Η υπηρεσία δεν απάντησε σωστά ($code)." })
            }
            return result
        } finally {
            connection.disconnect()
        }
    }

    fun exchangePairCode(context: Context, code: String): String {
        require(code.matches(Regex("^[0-9a-f]{64}$"))) { "Ο σύνδεσμος σύνδεσης δεν είναι έγκυρος." }
        val result = request("member-accounts", JSONObject()
            .put("action", "exchangeActivityPairCode").put("pairCode", code))
        val token = result.optString("memberToken")
        require(token.matches(Regex("^[0-9a-f]{64}$"))) { "Η σύνδεση δεν επέστρεψε έγκυρο token." }
        saveToken(context, token)
        return result.optJSONObject("member")?.optString("name").orEmpty()
    }

    fun login(context: Context, name: String, password: String): String {
        val result = request("member-accounts", JSONObject()
            .put("action", "login").put("name", name).put("password", password))
        if (result.optBoolean("mustChangePassword")) {
            throw IllegalStateException("Πρώτα όρισε τον προσωπικό σου κωδικό μέσα από την Ποδηλασία και μετά σύνδεσε τη Δραστηριότητα.")
        }
        val token = result.optString("memberToken")
        require(token.matches(Regex("^[0-9a-f]{64}$"))) { "Η σύνδεση δεν επέστρεψε έγκυρο token." }
        saveToken(context, token)
        return result.optJSONObject("member")?.optString("name").orEmpty()
    }

    fun connectedDestinationCount(context: Context): Int {
        var count = 0
        if (!readToken(context).isNullOrBlank()) count++
        if (!readZeldaDeviceToken(context).isNullOrBlank()) count++
        return count
    }

    suspend fun syncConnectedDestinations(context: Context, daily: JSONArray): JSONObject {
        val destinations = mutableListOf<Pair<String, String>>()
        readToken(context)?.let { destinations.add("member-accounts" to it) }
        readZeldaDeviceToken(context)?.let { destinations.add("zelda-device" to it) }
        if (destinations.isEmpty()) throw IllegalStateException("Δεν εντοπίστηκαν συνδεδεμένες εφαρμογές. Άνοιξε τις εφαρμογές σου και ενεργοποίησε από εκεί τη σύνδεση με το Activity.")
        val totalSteps = (0 until daily.length()).sumOf { daily.optJSONObject(it)?.optLong("steps") ?: 0L }
        if (daily.length() == 0 || totalSteps <= 0L) throw IllegalStateException("Δεν βρέθηκαν βήματα στο Health Connect. Συγχρόνισε τις πηγές σου και δοκίμασε ξανά.")
        var successful = 0
        var totalSaved = 0
        val failures = JSONArray()
        for ((destination, token) in destinations) {
            try {
                val response = if (destination == "member-accounts") {
                    request("activity-sync", JSONObject().put("action", "sync").put("days", daily), token)
                } else {
                    request("zelda-account", JSONObject().put("action", "zeldaDeviceSync").put("days", daily), token)
                }
                successful++
                totalSaved += response.optInt("saved")
            } catch (e: Exception) {
                failures.put(e.message ?: "Αποτυχία συγχρονισμού")
            }
        }
        return JSONObject()
            .put("connected", destinations.size)
            .put("successful", successful)
            .put("saved", totalSaved)
            .put("failures", failures)
    }

    suspend fun syncConnectedDestinations(context: Context, client: HealthConnectClient, days: Long = 7): JSONObject {
        val daily = HealthReader.dailySteps(client, days)
        return syncConnectedDestinations(context, daily)
    }

    suspend fun syncDailySteps(context: Context, client: HealthConnectClient, days: Long = 7): Int {
        val token = readToken(context) ?: throw IllegalStateException("Συνδέσου πρώτα με τον λογαριασμό της Ποδηλασίας.")
        val daily = HealthReader.dailySteps(client, days)
        val totalWatchSteps = (0 until daily.length()).sumOf { daily.optJSONObject(it)?.optLong("steps") ?: 0L }
        if (daily.length() == 0 || totalWatchSteps <= 0L) throw IllegalStateException("Δεν βρέθηκαν βήματα στο Health Connect. Συγχρόνισε τις πηγές σου και δοκίμασε ξανά.")
        val payload = JSONObject().put("action", "sync").put("days", daily)
        return request("activity-sync", payload, token).optInt("saved")
    }
    fun createZeldaPairUrl(context: Context): String {
        val token = readToken(context)
            ?: throw IllegalStateException("Συνδέσου πρώτα με τον λογαριασμό της Ποδηλασίας.")
        val result = request("activity-sync", JSONObject().put("action", "createZeldaPairCode"), token)
        val code = result.optString("pairCode")
        require(code.matches(Regex("^[0-9a-f]{64}$"))) { "Δεν δημιουργήθηκε έγκυρος σύνδεσμος Zelda." }
        return "https://seemsfunny21.github.io/zeldatraveler/#pair=" + code
    }
}
