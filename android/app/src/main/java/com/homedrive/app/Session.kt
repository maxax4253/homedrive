package com.homedrive.app

import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import android.os.Build
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.homedrive.app.core.Api
import com.homedrive.app.core.ApiException
import com.homedrive.app.core.SignIn
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class HomeDriveApp : Application() {
    lateinit var session: Session
        private set

    override fun onCreate() {
        super.onCreate()
        session = Session(this)
        Notifications.createChannels(this)
        OpenFiles.cleanOld(this)
    }
}

val Context.session: Session get() = (applicationContext as HomeDriveApp).session

/**
 * Who this phone is signed in as, and where. The sign-in token and this phone's
 * device key are kept encrypted with a key that never leaves the phone's
 * secure hardware (Android Keystore).
 */
class Session(private val context: Context) {
    private val prefs = context.getSharedPreferences("homedrive", Context.MODE_PRIVATE)
    private val secrets = Secrets(context)

    val server: String get() = prefs.getString("server", "") ?: ""
    val username: String get() = prefs.getString("username", "") ?: ""
    val isAdmin: Boolean get() = prefs.getBoolean("is_admin", false)
    val deviceId: String get() = prefs.getString("device_id", "") ?: ""

    // (A HomeDrive that doesn't use pairing gives no device key: the sign-in alone is enough there.)
    val signedIn: Boolean get() = server.isNotEmpty() && secrets.get(TOKEN).isNotEmpty()

    /** This phone is paired with server (it has a device key), even if signed out. */
    fun pairedWith(server: String, username: String): Boolean =
        secrets.get(DEVICE).isNotEmpty() && server == this.server && username.equals(this.username, ignoreCase = true)

    val deviceKey: String get() = secrets.get(DEVICE)

    /** Why the sign-in stopped working (shown on the sign-in screen), or null. */
    private val _problem = MutableStateFlow<String?>(null)
    val problem: StateFlow<String?> = _problem

    private val _changes = MutableStateFlow(0)

    /** Bumps whenever the account changes (signed in or out). */
    val changes: StateFlow<Int> = _changes

    @Volatile
    private var api: Api? = null

    @Synchronized
    fun api(): Api {
        api?.let { if (it.base == server) return it }
        return Api(server, secrets.get(TOKEN), secrets.get(DEVICE)).also { api = it }
    }

    /** Saves a sign-in. After pairing it carries a new device key; a plain sign-in keeps this phone's. */
    @SuppressLint("ApplySharedPref") // on disk before going on
    @Synchronized
    fun saveSignIn(server: String, s: SignIn) {
        val newDevice = s.deviceKey.isNotEmpty()
        val edit = prefs.edit()
            .putString("server", server)
            .putString("username", s.username)
            .putBoolean("is_admin", s.isAdmin)
            .putLong("token_time", System.currentTimeMillis())
        if (newDevice) edit.putString("device_id", s.deviceId)
        edit.commit()
        secrets.put(TOKEN, s.token)
        if (newDevice) secrets.put(DEVICE, s.deviceKey)
        api = null
        _problem.value = null
        _changes.value++
    }

    @SuppressLint("ApplySharedPref") // on disk before going on
    @Synchronized
    fun signOut() {
        secrets.remove(TOKEN)
        secrets.remove(DEVICE)
        prefs.edit().remove("device_id").remove("token_time").commit()
        api = null
        _problem.value = null
        _changes.value++
    }

    /**
     * The server said this sign-in no longer works. The token is dropped (the
     * device key is kept unless the phone was removed), and the app shows the
     * sign-in screen.
     */
    @Synchronized
    fun reportAuthProblem(e: ApiException) {
        if (!e.signedOut && !e.needsPairing) return
        secrets.remove(TOKEN)
        if (e.needsPairing) secrets.remove(DEVICE)
        api = null
        _problem.value = if (e.needsPairing) {
            "This phone was removed from your HomeDrive. Sign in again with a new pairing code."
        } else {
            "Your sign-in ran out (or your password changed). Sign in again."
        }
        _changes.value++
    }

    /** Renews the sign-in once a day, so a phone in use never gets signed out. */
    fun refreshIfDue() {
        if (!signedIn) return
        val last = prefs.getLong("token_time", 0)
        if (System.currentTimeMillis() - last < 24 * 3600_000L) return
        try {
            val token = api().refreshToken()
            secrets.put(TOKEN, token)
            api().token = token
            prefs.edit().putLong("token_time", System.currentTimeMillis()).apply()
        } catch (e: ApiException) {
            if (e.status == 404) { // an older HomeDrive: try again tomorrow
                prefs.edit().putLong("token_time", System.currentTimeMillis()).apply()
            } else {
                reportAuthProblem(e)
            }
        } catch (e: java.io.IOException) {
            // Offline: try again next time.
        }
    }

    /** What this phone is called in your HomeDrive's device list. */
    fun deviceName(): String {
        val named = try {
            Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)
        } catch (e: Exception) {
            null
        }
        val name = named?.takeIf { it.isNotBlank() } ?: Build.MODEL ?: "Phone"
        return "${name.take(40)} (Android)"
    }

    /** Asked once whether HomeDrive may show upload progress and problems. */
    var askedNotifications: Boolean
        get() = prefs.getBoolean("asked_notifications", false)
        set(v) = prefs.edit().putBoolean("asked_notifications", v).apply()

    /** The folder things shared to HomeDrive went to last time. */
    var shareFolder: String
        get() = prefs.getString("share_folder", "") ?: ""
        set(v) = prefs.edit().putString("share_folder", v).apply()

    // ---------------------------------------------------------------- photo backup settings

    var backupOn: Boolean
        get() = prefs.getBoolean("backup_on", false)
        set(v) = prefs.edit().putBoolean("backup_on", v).apply()

    var backupWifiOnly: Boolean
        get() = prefs.getBoolean("backup_wifi_only", true)
        set(v) = prefs.edit().putBoolean("backup_wifi_only", v).apply()

    var backupVideos: Boolean
        get() = prefs.getBoolean("backup_videos", true)
        set(v) = prefs.edit().putBoolean("backup_videos", v).apply()

    /** Where the backup has got to (see BackupRules.Place). On disk right away, so a photo is never uploaded twice. */
    var backupPlace: String
        get() = prefs.getString("backup_place", "") ?: ""
        @SuppressLint("ApplySharedPref")
        set(v) {
            prefs.edit().putString("backup_place", v).commit()
        }

    var backupCount: Int
        get() = prefs.getInt("backup_count", 0)
        set(v) = prefs.edit().putInt("backup_count", v).apply()

    var backupLast: Long
        get() = prefs.getLong("backup_last", 0)
        set(v) = prefs.edit().putLong("backup_last", v).apply()

    var backupError: String?
        get() = prefs.getString("backup_error", null)
        set(v) = prefs.edit().putString("backup_error", v).apply()

    companion object {
        private const val TOKEN = "token"
        private const val DEVICE = "device_key"
    }
}

/** Small secrets, encrypted with an Android Keystore key (written to disk right away). */
@SuppressLint("ApplySharedPref")
private class Secrets(context: Context) {
    private val prefs = context.getSharedPreferences("homedrive-secrets", Context.MODE_PRIVATE)
    private val alias = "homedrive-secrets"

    private fun key(): SecretKey? = try {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.secretKey ?: run {
            val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            gen.init(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            gen.generateKey()
        }
    } catch (e: Exception) {
        null
    }

    @Synchronized
    fun get(name: String): String {
        val v = prefs.getString(name, null) ?: return ""
        return when {
            v.startsWith("p:") -> v.substring(2) // the rare phone without a working Keystore
            v.startsWith("k:") -> try {
                val raw = Base64.decode(v.substring(2), Base64.NO_WRAP)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key() ?: return "", GCMParameterSpec(128, raw, 0, 12))
                String(cipher.doFinal(raw, 12, raw.size - 12), Charsets.UTF_8)
            } catch (e: Exception) {
                "" // can't be read anymore (e.g. the key was reset): sign in again
            }
            else -> ""
        }
    }

    @Synchronized
    fun put(name: String, value: String) {
        val k = key()
        val stored = if (k == null) {
            "p:$value"
        } else {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, k)
            val ct = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
            "k:" + Base64.encodeToString(cipher.iv + ct, Base64.NO_WRAP)
        }
        prefs.edit().putString(name, stored).commit()
    }

    @Synchronized
    fun remove(name: String) {
        prefs.edit().remove(name).commit()
    }
}
