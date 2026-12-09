package dev.seo1.sd2drive.data.store

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** 저장된 Pi. 토큰은 Keystore 키로 암호화한 값만 저장한다. */
@Serializable
data class SavedPi(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val host: String,
    val port: Int,
    val tokenEnc: String,
    val addedAt: Long = System.currentTimeMillis(),
) {
    val baseUrl: String
        get() = if (':' in host && !host.startsWith("[")) "http://[$host]:$port" else "http://$host:$port"
}

/** 화면에 쓰는 Pi (토큰 복호화됨, 메모리에만). */
data class PiTarget(val id: String, val name: String, val host: String, val port: Int, val token: String, val demo: Boolean = false) {
    val baseUrl: String
        get() = if (':' in host && !host.startsWith("[")) "http://[$host]:$port" else "http://$host:$port"
}

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "sd2drive")

class PiStore(private val context: Context) {
    private val kPis = stringPreferencesKey("pis")
    private val kSelected = stringPreferencesKey("selected")
    private val kNotifAsked = booleanPreferencesKey("notif_asked")
    private val kNotifyProgress = booleanPreferencesKey("notify_progress")
    private val kNotifyDone = booleanPreferencesKey("notify_done")
    private val kDashOnStart = booleanPreferencesKey("dashboard_on_start")
    private val json = Json { ignoreUnknownKeys = true }
    private val listSer = ListSerializer(SavedPi.serializer())

    val pis: Flow<List<SavedPi>> = context.dataStore.data.map { decode(it[kPis]) }
    val selectedId: Flow<String?> = context.dataStore.data.map { it[kSelected] }
    val notifyProgress: Flow<Boolean> = context.dataStore.data.map { it[kNotifyProgress] ?: true }
    val notifyDone: Flow<Boolean> = context.dataStore.data.map { it[kNotifyDone] ?: true }
    val dashboardOnStart: Flow<Boolean> = context.dataStore.data.map { it[kDashOnStart] ?: false }

    private fun decode(s: String?): List<SavedPi> =
        if (s.isNullOrBlank()) emptyList() else runCatching { json.decodeFromString(listSer, s) }.getOrDefault(emptyList())

    suspend fun selected(): PiTarget? {
        val prefs = context.dataStore.data.first()
        val list = decode(prefs[kPis])
        val pi = list.firstOrNull { it.id == prefs[kSelected] } ?: list.firstOrNull() ?: return null
        return toTarget(pi)
    }

    fun toTarget(pi: SavedPi): PiTarget? {
        val token = TokenCrypto.decrypt(pi.tokenEnc) ?: return null
        return PiTarget(pi.id, pi.name, pi.host, pi.port, token)
    }

    /** 같은 주소(host:port)면 덮어쓴다. 저장 후 선택한다. */
    suspend fun save(name: String, host: String, port: Int, token: String): SavedPi {
        var saved: SavedPi? = null
        context.dataStore.edit { prefs ->
            val list = decode(prefs[kPis]).toMutableList()
            val existing = list.indexOfFirst { it.host.equals(host, true) && it.port == port }
            val pi = SavedPi(
                id = if (existing >= 0) list[existing].id else UUID.randomUUID().toString(),
                name = name, host = host, port = port, tokenEnc = TokenCrypto.encrypt(token),
            )
            if (existing >= 0) list[existing] = pi else list.add(pi)
            prefs[kPis] = json.encodeToString(listSer, list)
            prefs[kSelected] = pi.id
            saved = pi
        }
        return saved!!
    }

    suspend fun select(id: String) {
        context.dataStore.edit { it[kSelected] = id }
    }

    suspend fun remove(id: String) {
        context.dataStore.edit { prefs ->
            val list = decode(prefs[kPis]).filterNot { it.id == id }
            prefs[kPis] = json.encodeToString(listSer, list)
            if (prefs[kSelected] == id) {
                list.firstOrNull()?.let { prefs[kSelected] = it.id } ?: prefs.remove(kSelected)
            }
        }
    }

    suspend fun notificationAsked(): Boolean = context.dataStore.data.first()[kNotifAsked] ?: false
    suspend fun setNotificationAsked() {
        context.dataStore.edit { it[kNotifAsked] = true }
    }

    suspend fun setNotifyProgress(v: Boolean) {
        context.dataStore.edit { it[kNotifyProgress] = v }
    }

    suspend fun setNotifyDone(v: Boolean) {
        context.dataStore.edit { it[kNotifyDone] = v }
    }

    suspend fun setDashboardOnStart(v: Boolean) {
        context.dataStore.edit { it[kDashOnStart] = v }
    }
}

/** Android Keystore AES-256-GCM. 키는 기기 밖으로 나가지 않는다. */
object TokenCrypto {
    private const val ALIAS = "sd2drive_token_key"
    private const val TRANSFORM = "AES/GCM/NoPadding"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    fun encrypt(plain: String): String {
        val c = Cipher.getInstance(TRANSFORM)
        c.init(Cipher.ENCRYPT_MODE, key())
        val ct = c.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(c.iv + ct, Base64.NO_WRAP)
    }

    fun decrypt(enc: String): String? = runCatching {
        val raw = Base64.decode(enc, Base64.NO_WRAP)
        val c = Cipher.getInstance(TRANSFORM)
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, raw, 0, 12))
        String(c.doFinal(raw, 12, raw.size - 12), Charsets.UTF_8)
    }.getOrNull()
}
