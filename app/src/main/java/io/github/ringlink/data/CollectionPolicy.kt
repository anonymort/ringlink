package io.github.ringlink.data

import android.content.Context
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

/** Bedtimes are local wall clock. Imported shifts are absolute intervals, including across DST. */
data class ProtectedTime(
    val from: Int, val to: Int, val manual: Boolean,
    val shifts: List<Pair<Long, Long>> = emptyList(),
) {
    fun active(at: ZonedDateTime): Boolean {
        val hour = at.hour
        return manual || shifts.any { at.toInstant().toEpochMilli() in it.first until it.second } ||
            (if (from <= to) hour in from until to else hour >= from || hour < to)
    }

    fun permits(at: ZonedDateTime, setup: Boolean): Boolean =
        !active(at) || (setup && !manual && shifts.none { at.toInstant().toEpochMilli() in it.first until it.second })

    fun nextChange(now: ZonedDateTime): ZonedDateTime? {
        if (manual) return null
        val candidates = (0L..3L).flatMap { day ->
            listOf(from, to).flatMap { hour ->
                val t = now.toLocalDate().plusDays(day).atTime(hour, 0).atZone(now.zone)
                listOf(t, t.withLaterOffsetAtOverlap())
            }
        } + shifts.flatMap { listOf(it.first, it.second) }.map { Instant.ofEpochMilli(it).atZone(now.zone) }
        return candidates.filter { it.isAfter(now) && active(it) != active(now) }.minOrNull()
    }
}

class CollectionPolicy(context: Context) {
    private val p = context.getSharedPreferences("collector-local", Context.MODE_PRIVATE)
    // Consent is per installation and per set of rings. Adding a restored or new ring never opts it in.
    private val settings = Settings(context)
    private fun addresses() = settings.rings.map { it.address }.toSet()
    fun canConnect(): Boolean {
        val rings = addresses()
        return rings.isNotEmpty() && p.getStringSet("allowed", emptySet()) == rings
    }
    companion object {
        // Never persist a sleep exception across process death or reboot.
        @Volatile private var setupUntil = 0L
    }
    fun setupRemaining() = (setupUntil - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0)
    fun setup(enabled: Boolean) {
        setupUntil = if (enabled && canConnect()) android.os.SystemClock.elapsedRealtime() + 600_000 else 0L
    }
    fun allow(on: Boolean) {
        setup(false)
        check(p.edit().putStringSet("allowed", if (on) addresses() else emptySet()).commit())
    }
    fun protectedTime() = ProtectedTime(settings.quietFromHour, settings.quietToHour,
        p.getBoolean("hold", false), shifts())
    fun canCollect() = canConnect() && protectedTime().permits(ZonedDateTime.now(), setupRemaining() > 0)
    fun manual(on: Boolean) { setup(false); p.edit().putBoolean("hold", on).apply() }
    fun shifts() = p.getStringSet("windows", emptySet()).orEmpty().mapNotNull { s ->
        val a = s.substringBefore(':').toLongOrNull() ?: return@mapNotNull null
        val b = s.substringAfter(':').toLongOrNull() ?: return@mapNotNull null
        (a to b).takeIf { b > System.currentTimeMillis() && a < b }
    }.sortedBy { it.first }
    fun shifts(windows: List<Pair<Long,Long>>) {
        p.edit().putStringSet("windows", windows.map { "${it.first}:${it.second}" }.toSet()).apply()
    }
    fun intervalMs() = p.getInt("hours", 6).coerceIn(1,24) * 3_600_000L
    fun hours(n: Int) { p.edit().putInt("hours", n.coerceIn(1,24)).apply() }
    fun statusGapMs() = if (p.getBoolean("economy", true)) 120_000L else 60_000L
    fun rssiGapMs() = 300_000L
    fun economy(on: Boolean) { p.edit().putBoolean("economy", on).apply() }
}
