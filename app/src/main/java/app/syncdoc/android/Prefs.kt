package app.syncdoc.android

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import java.io.File

/** App settings and live sync status (the UI listens to changes). */
class Prefs(ctx: Context) {
    val sp: SharedPreferences = ctx.getSharedPreferences("syncdoc", Context.MODE_PRIVATE)

    var server: String
        get() = sp.getString("server", "")!!
        set(v) = sp.edit().putString("server", v).apply()
    var username: String
        get() = sp.getString("username", "")!!
        set(v) = sp.edit().putString("username", v).apply()
    var token: String
        get() = sp.getString("token", "")!!
        set(v) = sp.edit().putString("token", v).apply()
    var wifiOnly: Boolean
        get() = sp.getBoolean("wifiOnly", true)
        set(v) = sp.edit().putBoolean("wifiOnly", v).apply()
    var folder: String
        get() = sp.getString("folder", null)
            ?: File(Environment.getExternalStorageDirectory(), "SyncDoc").absolutePath
        set(v) = sp.edit().putString("folder", v).apply()

    /** The user's rights, saved after each sync for the file browser. */
    var perms: Perms
        get() = runCatching { Perms.from(org.json.JSONObject(sp.getString("perms", "")!!)) }.getOrNull() ?: Perms.UNRESTRICTED
        set(v) = sp.edit().putString("perms", v.toJson().toString()).apply()

    val configured get() = server.isNotEmpty() && token.isNotEmpty()
    val root get() = File(folder)

    // status
    val status: String get() = sp.getString("status", "")!!
    val statusError: Boolean get() = sp.getBoolean("statusError", false)
    val syncing: Boolean get() = sp.getBoolean("syncing", false)
    val lastSync: Long get() = sp.getLong("lastSync", 0)

    fun setStatus(text: String, error: Boolean = false, syncing: Boolean = false, done: Boolean = false) {
        val e = sp.edit().putString("status", text).putBoolean("statusError", error).putBoolean("syncing", syncing)
        if (done) e.putLong("lastSync", System.currentTimeMillis())
        e.apply()
    }

    fun logout() {
        sp.edit().remove("token").remove("status").remove("lastSync").remove("perms").putBoolean("syncing", false).apply()
    }
}

fun hasStorageAccess(ctx: Context): Boolean =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Environment.isExternalStorageManager()
    else ctx.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

const val CHANNEL_ID = "sync"

fun ensureChannel(ctx: Context) {
    val nm = ctx.getSystemService(NotificationManager::class.java)
    if (nm.getNotificationChannel(CHANNEL_ID) == null) {
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, ctx.getString(R.string.channel_name), NotificationManager.IMPORTANCE_DEFAULT)
        )
    }
}

fun humanSize(n: Long): String {
    if (n < 1024) return "$n o"
    val units = arrayOf("Ko", "Mo", "Go", "To")
    var v = n.toDouble()
    var i = -1
    do { v /= 1024; i++ } while (v >= 1024 && i < units.size - 1)
    return if (v < 10) String.format("%.1f %s", v, units[i]) else String.format("%.0f %s", v, units[i])
}
