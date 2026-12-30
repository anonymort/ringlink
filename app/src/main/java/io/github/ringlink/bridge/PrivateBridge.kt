package io.github.ringlink.bridge

import android.content.*
import android.content.pm.PackageManager
import android.database.MatrixCursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import io.github.ringlink.ble.RingService
import io.github.ringlink.data.*
import io.github.ringlink.protocol.RingClock
import io.github.ringlink.health.SleepInput
import io.github.ringlink.health.SleepDetector
import kotlinx.coroutines.*
import java.time.Instant

object Scopes {
    val units = linkedMapOf("heart" to "bpm", "hrv" to "ms", "oxygen" to "%",
        "respiration" to "/min", "motion" to "counts", "temperature" to "°C",
        "battery" to "%", "steps" to "steps", "sleep" to "seconds")
    fun prefs(c: Context) = c.getSharedPreferences("local-bridge", Context.MODE_PRIVATE)
    fun revoke(c: Context) {
        check(prefs(c).edit().clear().commit()) { "Cannot revoke companion access" }
    }

    fun allowed(c: Context, app: String, field: String, now: Long = System.currentTimeMillis()): Boolean {
        val p = prefs(c)
        if (!AccessWindow.matchesRing(p.getString("ring", null), Settings(c).primaryAddress)) return false
        return AccessWindow.permits(app, p.getString("app", null), field,
            p.getStringSet("fields", emptySet()).orEmpty(), now, p.getLong("until", 0L))
    }
}

/** A local Binder API. No socket, credentials, network job, export trigger or BLE read. */
class PrivateBridge : ContentProvider() {
    override fun onCreate() = true
    private val c get() = requireNotNull(context)
    private fun authorised(field: String): String {
        val pkg = callingPackage ?: throw SecurityException()
        val uid = Binder.getCallingUid()
        if (c.packageManager.checkSignatures(uid, c.applicationInfo.uid) != PackageManager.SIGNATURE_MATCH ||
            !Scopes.allowed(c,pkg,field)) throw SecurityException("Bridge access disabled")
        return pkg
    }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?): MatrixCursor {
        val path = uri.pathSegments
        require(path.size == 2 && path.first() == "v1")
        val key = path.last()
        require(key in Scopes.units)
        val pkg = authorised(key)
        val now = System.currentTimeMillis()
        val end = uri.getQueryParameter("until")?.toLong() ?: now
        val start = uri.getQueryParameter("from")?.toLong() ?: end-86400000
        require(start in 1 until end && end <= now && end - start <= 604800000)
        val limit = (uri.getQueryParameter("limit")?.toInt() ?: 100).coerceIn(1, 500)
        val latest = uri.getQueryParameter("latest") == "1"
        val result = MatrixCursor(arrayOf("utc","value","unit","quality","source","gap_seconds"))
        val settings = Settings(c)
        val ring = settings.primaryAddress ?: return result
        val clock = RingClock(settings.epochAnchor)
        val dao = RingDatabase.get(c).dao()
        val readings = sortedMapOf<Long,Pair<Number,String>>()
        fun put(at: Long, v: Number?, quality: String) {
            if (at in start until end && v != null) readings[at] = v to quality
        }
        runBlocking(Dispatchers.IO) {
            when (key) {
                "battery","temperature" -> dao.bridgeStates(ring,start,end).forEach {
                    if (key == "battery") put(it.recordedAt,it.batteryPercent,"cached")
                    else if (!it.onCharger && it.skinTempA in 30.0..43.0) put(it.recordedAt,it.skinTempA,"finger A")
                }
                "steps" -> dao.stepQuartersForRing(ring,start,end).filter { it.worn }.forEach {
                    put(it.startMillis,it.steps,"quarter")
                }
                else -> {
                    if (!settings.epochCalibrated || !RingRepository(dao).timelinesVerified(clock.epoch())) return@runBlocking
                    val rows = dao.epochsBetween(clock.recordCounterForNow(start/1000),clock.recordCounterForNow(end/1000))
                        .filter { it.ringId == ring }
                    if (key == "sleep") {
                        if (settings.estimateSleep) SleepDetector.detect(rows.map { SleepInput(it.counter,it.heartRate,it.motionSum) })
                            .forEach { put(clock.toEpochMillis(it.startCounter),it.seconds,"estimated in window") }
                    } else rows.forEach {
                        val v: Number? = when (key) {
                            "heart" -> it.heartRate
                            "hrv" -> it.hrvRmssd
                            "oxygen" -> it.spo2
                            "respiration" -> it.respiratoryRate
                            "motion" -> it.motionSum
                            else -> null
                        }
                        put(clock.toEpochMillis(it.counter),v,"confidence ${it.confidence}")
                    }
                }
            }
        }
        if (!Scopes.allowed(c,pkg,key) || settings.primaryAddress != ring) throw SecurityException()
        var previous: Long? = null
        val list = readings.entries.toList()
        for ((t,pair) in if (latest) list.takeLast(1) else list.take(limit)) {
            result.addRow(arrayOf(Instant.ofEpochMilli(t).toString(),pair.first,Scopes.units[key],pair.second,
                "RingLink local",previous?.let { (t-it)/1000 }))
            previous = t
        }
        return result
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        require(method == "v1.remind")
        val pkg = authorised("buzz")
        val id = requireNotNull(arg).also { require(it.matches(Regex("[A-Za-z0-9_-]{8,80}"))) }
        val expiry = extras?.getLong("expiresUtcMs") ?: 0
        fun answer(status: String) = Bundle().apply { putString("status", status) }
        val now = System.currentTimeMillis()
        AccessWindow.alert(now,expiry,0,0)?.let { return answer(it) }
        val policy = CollectionPolicy(c)
        if (!policy.canCollect()) return answer("suppressed")
        val service = RingService.instance ?: return answer("unavailable")
        if (RingService.observable.value.rings.none { it.connected }) return answer("unavailable")
        val receipt = c.getSharedPreferences("local-reminders", 0)
        synchronized(this) {
            AccessWindow.alert(now,expiry,receipt.getLong(id,0L),receipt.getLong("_at",0))?.let { return answer(it) }
            val write = receipt.edit()
            receipt.all.forEach { (k,v) -> if (v is Long && v < now) write.remove(k) }
            if (!write.putLong(id,now+60000).putLong("_at",now).commit()) return answer("unconfirmed")
        }
        val ok = runBlocking(Dispatchers.IO) {
            withTimeoutOrNull(4000) {
                service.buzz("reminder", RingService.BuzzPattern.REMINDER) { Scopes.allowed(c,pkg,"buzz") && System.currentTimeMillis()<expiry && policy.canCollect() }
            }
        }
        return answer(if (ok == true) "delivered" else if (System.currentTimeMillis()>=expiry) "expired" else "unconfirmed")
    }
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
}
