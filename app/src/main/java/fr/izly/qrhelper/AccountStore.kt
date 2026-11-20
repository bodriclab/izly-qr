package fr.izly.qrhelper

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class Account(val id: String = UUID.randomUUID().toString(), val label: String, val username: String, val pin: String)

/** Accounts stored in EncryptedSharedPreferences (AES-256, key in Android Keystore). */
class AccountStore(ctx: Context) {
    private val prefs = EncryptedSharedPreferences.create(
        ctx, "izly_accounts",
        MasterKey.Builder(ctx).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

    fun load(): List<Account> {
        val arr = JSONArray(prefs.getString("accounts", "[]"))
        return (0 until arr.length()).map { arr.getJSONObject(it) }.map {
            Account(it.getString("id"), it.getString("label"), it.getString("username"), it.getString("pin"))
        }
    }

    fun save(list: List<Account>) {
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("id", it.id).put("label", it.label).put("username", it.username).put("pin", it.pin)) }
        prefs.edit().putString("accounts", arr.toString()).apply()
    }
}
