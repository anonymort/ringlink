package io.github.ringlink.ble

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build

/** Service diagnostics are local to this installation and deliberately excluded from portable backups. */
internal class OutcomeStore(context: Context) {
    private val prefs = context.getSharedPreferences("collection-outcomes", Context.MODE_PRIVATE)

    fun load(key: String) = RingOutcome(
        connectedAt = prefs.getLong("$key-connected", 0L),
        attemptedAt = prefs.getLong("$key-tried", 0L),
        successAt = prefs.getLong("$key-finished", 0L),
        newestAt = prefs.getLong("$key-sample", 0L),
        epochs = prefs.getInt("$key-vitals", 0),
        sport = prefs.getInt("$key-sport", 0),
        failure = prefs.getString("$key-reason", null),
        failures = prefs.getInt("$key-failed", 0),
        compatibility = prefs.getBoolean("$key-compat", false),
        partial = prefs.getBoolean("$key-partial", false),
    )

    fun save(key: String, result: RingOutcome) {
        prefs.edit().putLong("$key-connected", result.connectedAt)
            .putLong("$key-tried", result.attemptedAt).putLong("$key-finished", result.successAt)
            .putLong("$key-sample", result.newestAt).putInt("$key-vitals", result.epochs)
            .putInt("$key-sport", result.sport).putString("$key-reason", result.failure)
            .putBoolean("$key-compat", result.compatibility)
            .putInt("$key-failed", result.failures).putBoolean("$key-partial", result.partial)
            .apply()
    }
}

/** Request a user-initiated return when One UI won't allow a background launch. Never start a service here. */
internal object RecoveryNotice {
    private const val CHANNEL = "collection_recovery"
    private const val NOTICE = 1327

    fun clear(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.cancel(NOTICE)
    }

    fun show(context: Context) {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return
        val click = PendingIntent.getActivity(context, NOTICE, launch.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        runCatching {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "Collection recovery", NotificationManager.IMPORTANCE_LOW))
            manager.notify(NOTICE, Notification.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle("RingLink connection stopped")
                .setContentText("Open RingLink to check permissions and resume.")
                .setContentIntent(click).setAutoCancel(true).setOnlyAlertOnce(true).build())
        }
    }
}
