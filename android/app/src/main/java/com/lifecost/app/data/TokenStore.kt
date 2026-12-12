package com.lifecost.app.data

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.lifecost.app.net.ApiFactory
import com.lifecost.app.net.AuthData
import java.util.Base64
import org.json.JSONObject

interface SyncSession {
    val token: String
    val userId: Long
    var lastSyncTime: String
}

interface LedgerSession : SyncSession {
    fun cachedBudget(owner: Long, month: String): Double?
    fun saveBudget(owner: Long, month: String, amount: Double?)
    fun clear()
}

class TokenStore(context: Context) : LedgerSession {
    private val prefs: SharedPreferences = EncryptedSharedPreferences.create(
        context,
        "lifecost_secure",
        MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
    )
    private val plain: SharedPreferences =
        context.getSharedPreferences("lifecost_plain", Context.MODE_PRIVATE)

    override val token: String get() = prefs.getString("token", "") ?: ""
    override val userId: Long get() = prefs.getLong("user_id", 0)
    val isLoggedIn: Boolean get() = token.isNotEmpty() && userId > 0

    init {
        if (token.isNotEmpty() && userId == 0L) {
            val previousUrl = plain.getString("server_url", null)?.trimEnd('/')
            val owner = runCatching {
                val payload = Base64.getUrlDecoder().decode(token.split('.')[1])
                JSONObject(String(payload, Charsets.UTF_8)).getLong("uid")
            }.getOrNull()
            if (owner != null && owner > 0 && previousUrl == ApiFactory.BASE_URL.trimEnd('/')) {
                prefs.edit(commit = true) {
                    putLong("user_id", owner)
                    putLong("legacy_owner", owner)
                }
            } else {
                clear()
            }
        }
        if (plain.contains("server_url")) plain.edit { remove("server_url") }
    }

    fun save(data: AuthData) {
        check(data.token.isNotBlank() && data.userId > 0) { "登录信息不完整" }
        prefs.edit {
            putString("token", data.token)
            putLong("user_id", data.userId)
        }
    }

    fun databaseName(owner: Long): String {
        require(owner > 0)
        return if (prefs.getLong("legacy_owner", 0) == owner) "lifecost.db" else "lifecost-$owner.db"
    }

    override fun cachedBudget(owner: Long, month: String): Double? =
        prefs.getLong("budget_${owner}_$month", 0L).takeIf { it > 0 }?.let { it / 100.0 }

    override fun saveBudget(owner: Long, month: String, amount: Double?) {
        val key = "budget_${owner}_$month"
        prefs.edit {
            if (amount == null) remove(key) else putLong(key, Math.round(amount * 100))
        }
    }

    override var lastSyncTime: String
        get() = plain.getString("last_sync_$userId", null) ?: "1970-01-01T00:00:00.000Z"
        set(value) {
            val key = "last_sync_$userId"
            plain.edit { putString(key, value) }
        }

    override fun clear() {
        prefs.edit {
            remove("token")
            remove("user_id")
        }
        plain.edit { remove("last_sync") }
    }
}
