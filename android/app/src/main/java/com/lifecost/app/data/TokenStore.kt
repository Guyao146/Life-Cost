package com.lifecost.app.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * 安全存储：JWT token + 服务器地址 + 上次同步时间。
 * token 用 EncryptedSharedPreferences 加密保存。
 */
class TokenStore(context: Context) {
    private val prefs: SharedPreferences = EncryptedSharedPreferences.create(
        context,
        "lifecost_secure",
        MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
    )
    private val plain: SharedPreferences =
        context.getSharedPreferences("lifecost_plain", Context.MODE_PRIVATE)

    var token: String
        get() = prefs.getString("token", "") ?: ""
        set(v) = prefs.edit().putString("token", v).apply()

    val isLoggedIn: Boolean get() = token.isNotEmpty()

    // 服务器地址：默认电脑局域网地址，设置页可改（支持 http 内网 IP）
    var serverUrl: String
        get() = plain.getString("server_url", "http://192.168.1.100:3000") ?: ""
        set(v) = plain.edit().putString("server_url", v.trimEnd('/')).apply()

    var lastSyncTime: String
        get() = plain.getString("last_sync", "1970-01-01T00:00:00.000Z") ?: "1970-01-01T00:00:00.000Z"
        set(v) = plain.edit().putString("last_sync", v).apply()

    fun clear() {
        prefs.edit().clear().apply()
        plain.edit().remove("last_sync").apply()
    }
}
