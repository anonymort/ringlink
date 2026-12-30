package io.github.ringlink.trigger

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import io.github.ringlink.L
import io.github.ringlink.ble.RingService
import io.github.ringlink.data.Settings

/** Only allowlisted apps trigger alerts. Ignore message text and never replay stale events. */
class RingNotificationListener : NotificationListenerService() {

    private lateinit var settings: Settings

    override fun onCreate() {
        super.onCreate()
        settings = Settings(this)
    }

    override fun onListenerConnected() {
        L.i("notification listener connected")
    }

    override fun onListenerDisconnected() {
        // Worth shouting about: while unbound, no notification will ever buzz the ring.
        L.w("notification listener disconnected — asking the system to rebind")
        runCatching { requestRebind(RingService.listenerComponent(this)) }
    }

    private val seen = LinkedHashMap<String, Int>()

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (!settings.buzzOnNotifications) return
        if (sbn.packageName !in getSharedPreferences("haptics", 0).getStringSet("packages", emptySet()).orEmpty()) return
        if (System.currentTimeMillis() - sbn.postTime !in 0L..15000L) return
        if (!shouldBuzz(sbn)) return
        if (!isNew(sbn)) return

        val key = sbn.packageName
        runCatching { RingService.buzzFor(this, key) }
            .onFailure { L.e("could not request buzz", it) }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        synchronized(seen) { seen.remove(sbn.key) }
    }

    private fun isNew(sbn: StatusBarNotification): Boolean {
        val signature = signatureOf(sbn)
        synchronized(seen) {
            if (seen[sbn.key] == signature) return false
            if (seen.size >= MAX_TRACKED && seen.isNotEmpty()) {
                seen.remove(seen.keys.first())
            }
            seen[sbn.key] = signature
        }
        return true
    }

    private fun signatureOf(sbn: StatusBarNotification): Int =
        (sbn.notification.number to sbn.notification.`when`).hashCode()

    private companion object {
        /** Bounded: a phone sees a great many notifications over a long uptime. */
        const val MAX_TRACKED = 256
    }

    private fun shouldBuzz(sbn: StatusBarNotification): Boolean {
        if (sbn.packageName == packageName) return false
        if (sbn.packageName in settings.mutedPackages) return false

        val n = sbn.notification

        // Calls and alarms first: they are the most important things to feel, and they are exactly
        // the ones posted as ongoing foreground-service notifications, so the flag rules below
        // would otherwise throw them away. WhatsApp/Telegram/Signal calls all land here.
        if (n.category == Notification.CATEGORY_CALL ||
            n.category == Notification.CATEGORY_ALARM ||
            n.fullScreenIntent != null
        ) return true

        // "Ongoing" means undismissable, not uninteresting — but these categories really are
        // background noise: media transport controls, sync progress, VPN and battery status.
        when (n.category) {
            Notification.CATEGORY_TRANSPORT,
            Notification.CATEGORY_SERVICE,
            Notification.CATEGORY_PROGRESS,
            Notification.CATEGORY_SYSTEM,
            Notification.CATEGORY_STATUS,
            -> return false
        }

        // A bundle summary duplicates its children, which arrive as their own notifications.
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return false

        // Deliberately NOT filtered: FLAG_LOCAL_ONLY. It asks companion *screens* not to mirror the
        // notification's content — every app with a Wear OS counterpart sets it. Treating it as
        // "do not alert" silently muted whole apps, which is precisely the reported symptom.
        return true
    }
}
