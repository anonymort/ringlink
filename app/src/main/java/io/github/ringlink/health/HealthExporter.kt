package io.github.ringlink.health

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.github.ringlink.data.RingDatabase
import io.github.ringlink.data.RingRepository
import io.github.ringlink.data.Settings
import io.github.ringlink.data.StepStore
import io.github.ringlink.protocol.Descriptor
import io.github.ringlink.protocol.RingClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * Export is strictly downstream from Room. Each metric has its own consent, watermark and
 * per-source write receipts. A denied permission never consumes another metric's queued rows.
 */
class HealthExporter(
    context: Context,
    private val repo: RingRepository,
    private val settings: Settings,
) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("health-export", Context.MODE_PRIVATE)
    private val writer = HealthConnectWriter(app)
    private val dao = RingDatabase.get(app).dao()
    private val steps = StepStore(dao, settings)
    private val ledger = HealthLedger.get(app)

    internal val plan: ExportPlan
        get() = ExportPlan(
            Metric.values().filterTo(mutableSetOf()) { it.name in prefs.getStringSet("selected", emptySet()).orEmpty() },
            prefs.getLong("since", Long.MAX_VALUE),
            prefs.getBoolean("overnight", false),
        )

    fun isAvailable() = writer.isAvailable()
    internal fun temperatureAvailable() = writer.skinTemperatureSupported()
    internal fun supported(p: ExportPlan) = p.supported(temperatureAvailable(), settings.estimateSleep)
    internal fun permission(m: Metric) = writer.permission(m)
    val permissions: Set<String> get() = supported(plan).mapTo(mutableSetOf()) { permission(it) }
    internal suspend fun granted(): Set<String> = if (isAvailable()) writer.grantedPermissions() else emptySet()
    suspend fun hasPermissions(): Boolean {
        val requested = permissions
        return requested.isNotEmpty() && granted().any { it in requested }
    }
    internal fun status(m: Metric) = prefs.getString("status-${m.name}", null)
    private fun clock() = RingClock(settings.epochAnchor, settings.epochCalibrated)

    /** Called only after the user has seen the time range, counts and origin and opted in. */
    internal fun applyPlan(p: ExportPlan) {
        val edit = prefs.edit().putStringSet("selected", p.metrics.mapTo(mutableSetOf()) { it.name })
            .putLong("since", p.since).putBoolean("overnight", p.overnight)
            .putLong("revision", System.currentTimeMillis())
        for (m in Metric.values()) {
            edit.remove("through-${m.name}")
            edit.remove("status-${m.name}")
        }
        edit.apply()
    }

    internal fun observe(refresh: () -> Unit): () -> Unit {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> refresh() }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        return { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    internal fun retry() = HealthWorker.schedule(app)

    internal data class Selection(
        val records: List<Output>,
        val missing: Int = 0,
        val coverage: Map<String, List<Long>> = emptyMap(),
    )

    private suspend fun outputs(
        m: Metric,
        p: ExportPlan,
        until: Long,
        clock: RingClock,
    ): Selection {
        val from = p.since
        val items = mutableListOf<Output>()
        var missing = 0
        var coverage: Map<String, List<Long>> = emptyMap()
        when (m) {
            Metric.STEPS -> {
                // The sport channel's cadence is unknown. Never stack it with the same walk
                // reconstructed from phone-timed quarters. Raw sport samples remain in SQLite.
                steps.refresh()
                for (q in steps.quarters(from, until)) {
                    if (!q.worn || q.steps !in 1..65535) continue
                    items += Output(m, q.ringId, q.startMillis, q.startMillis, q.startMillis + HOUR / 4, q.steps.toDouble())
                }
            }
            Metric.TEMPERATURE -> {
                for (ring in dao.readingRings()) {
                    val hours = dao.stepReadings(ring, from, until)
                        .filter { !it.onCharger && it.skinTempA in Descriptor.WORN_SKIN_TEMP_C..42.0 }
                        .groupBy { Math.floorDiv(it.recordedAt, HOUR) * HOUR }
                    for ((start, rows) in hours) {
                        if (start < from || start + HOUR > until) continue
                        val median = rows.map { it.skinTempA }.sorted()[rows.size / 2]
                        items += Output(m, ring, start, start, start + HOUR, median,
                            rows.map { it.recordedAt to it.skinTempA - median })
                    }
                }
            }
            Metric.SLEEP -> {
                val rows = repo.epochsBetween(
                    clock.recordCounterForNow((from - DAY) / 1000),
                    clock.recordCounterForNow(until / 1000),
                ).groupBy { it.ringId }
                coverage = rows.mapValues { (_, epochs) -> epochs.map { clock.toEpochMillis(it.counter) } }
                for ((ring, epochs) in rows) {
                    val detected = SleepDetector.detect(epochs.map { SleepInput(it.counter, it.heartRate, it.motionSum) })
                    for (period in detected) {
                        val start = clock.toEpochMillis(period.startCounter)
                        val end = clock.toEpochMillis(period.endCounter)
                        // A final waking period is required. Never publish an open or fragmented night.
                        if (start < from || end - start > DAY ||
                            !covered(coverage.getValue(ring), start - HOUR / 2, end + HOUR / 2)
                        ) continue
                        items += Output(m, ring, period.startCounter, start, end)
                    }
                }
            }
            else -> {
                val rows = repo.epochsBetween(
                    clock.recordCounterForNow(from / 1000), clock.recordCounterForNow(until / 1000),
                )
                for (row in rows) {
                    if (!p.includes(m, clock.toEpochMillis(row.counter))) continue
                    val output = epochOutput(row, m, clock)
                    if (output == null) missing++ else items += output
                }
            }
        }
        val eligible = items.filter { it.eligible(p, until) }
        if (m != Metric.SLEEP) return Selection(eligible, missing)
        val known = ledger.receipts(m, from, until).values
        val safe = eligible.filter { safeReplacement(it, known, coverage, from, until) }
        return Selection(safe, eligible.size - safe.size, coverage)
    }

    private suspend fun verified(clock: RingClock) =
        clock.isCalibrated() && repo.timelinesVerified(clock.epoch())

    internal suspend fun preview(p: ExportPlan, until: Long): String = withContext(Dispatchers.IO) {
        val clock = clock()
        if (!verified(clock)) return@withContext "Waiting for verified ring time. Nothing will be written yet."
        val lines = mutableListOf<String>()
        for (m in supported(p)) {
            val selected = outputs(m, p, until, clock)
            val count = selected.records.size
            val gap = if (selected.missing > 0) " (${selected.missing} unavailable)" else ""
            lines += "${m.label}   $count$gap"
        }
        lines.joinToString("\n").ifEmpty { "No supported selection" }
    }

    private fun current(revision: Long): Boolean =
        settings.exportToHealthConnect && prefs.getLong("revision", 0) == revision

    /** Per-batch upserts survive process death at either side of the ledger commit. */
    private suspend fun write(
        m: Metric, p: ExportPlan, until: Long, clock: RingClock, revision: Long,
    ): Int {
        val selected = outputs(m, p, until, clock)
        val prior = ledger.receipts(m, p.since, until)
        var count = 0
        for (chunk in selected.records.chunked(200)) {
            val changes = chunk.mapNotNull { o ->
                val old = prior[o.id]
                if (old != null && (old.start < p.since || old.end > until)) return@mapNotNull null
                val receipt = o.update(old, System.currentTimeMillis(), old != null && old.version < revision)
                receipt?.let { o to it }
            }
            if (changes.isEmpty()) continue
            check(current(revision) && (m != Metric.SLEEP || settings.estimateSleep))
            writer.insert(changes)
            ledger.commit(m, changes.map { it.second })
            count += changes.size
        }
        if (m == Metric.SLEEP && current(revision) && settings.estimateSleep) {
            // Only replacements with an actual receipt can retire an earlier estimate. No
            // deletion on a failed insert, a partial restore, a missing interval or another app.
            val saved = ledger.receipts(m, p.since, until)
            val confirmed = selected.records.filter { saved[it.id]?.fingerprint == it.fingerprint() }
            val obsolete = obsoleteSleep(prior.values.toList(), confirmed, selected.coverage, p.since, until)
            if (obsolete.isNotEmpty() && current(revision)) {
                writer.retireSleep(obsolete)
                ledger.retire(obsolete)
            }
        }
        if (current(revision)) {
            val status = "$count written · ${selected.records.size} eligible · ${selected.missing} missing"
            check(prefs.edit().putLong("through-${m.name}", until)
                .putString("status-${m.name}", status).commit())
        }
        return count
    }

    /** Count pending per-metric records, including locally held types awaiting grants. */
    suspend fun pendingCountForRing(address: String): Int? = withContext(Dispatchers.IO) {
        val p = plan
        val clock = clock()
        if (!settings.exportToHealthConnect || p.metrics.isEmpty() || !verified(clock)) return@withContext null
        val revision = prefs.getLong("revision", 0)
        val now = System.currentTimeMillis()
        var total = 0
        for (m in supported(p)) {
            val through = prefs.getLong("through-${m.name}", p.since)
            var from = maxOf(p.since, minOf(through, now) - 7 * DAY)
            while (from < now) {
                val until = minOf(now, from + 30 * DAY)
                val known = ledger.receipts(m, from, until)
                total += outputs(m, p.copy(since = from), until, clock).records.count { o ->
                    val old = known[o.id]
                    o.ring == address && o.update(old, now, old != null && old.version < revision) != null
                }
                from = until
            }
        }
        total
    }

    /** Called after a normal ring sync. Any retry reads Room independently from Bluetooth. */
    suspend fun exportAllPending(clock: RingClock): Int = try {
        val (count, again) = exportPass(clock)
        if (again) retry()
        count
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        retry()
        0
    }

    internal suspend fun exportPass(clock: RingClock = clock()): Pair<Int, Boolean> = withContext(Dispatchers.IO) {
        lock.withLock {
            val revision = prefs.getLong("revision", 0)
            val p = plan
            if (!current(revision) || p.metrics.isEmpty() || !isAvailable() || !verified(clock)) {
                return@withLock 0 to false
            }
            val allowed = granted()
            val selected = supported(p)
            val ready = selected.filterTo(mutableSetOf()) { permission(it) in allowed }
            val now = System.currentTimeMillis()
            var total = 0
            var more = false
            val failed = runMetrics(selected, ready) { m ->
                // Retain the oldest unfinished window after a permission outage. Revisit the tail
                // for late readings, backfilled fields and sleep periods that finished since.
                val previous = prefs.getLong("through-${m.name}", p.since)
                val from = maxOf(p.since, minOf(previous, now) - 7 * DAY)
                val until = minOf(now, from + 30 * DAY)
                if (until > from) total += write(m, p.copy(since = from), until, clock, revision)
                if (until < now) more = true
            }
            if (current(revision)) for (m in failed) {
                prefs.edit().putString("status-${m.name}", "Paused · local retry pending").apply()
            }
            total to (more || failed.isNotEmpty())
        }
    }

    private companion object {
        val lock = Mutex()
    }
}

/** Retry only stored data. Never bind to RingService, start a scan or connect a ring. */
class HealthWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val settings = Settings(applicationContext)
        if (!settings.exportToHealthConnect) return Result.success()
        val repo = RingRepository(RingDatabase.get(applicationContext).dao())
        return try {
            val (_, again) = HealthExporter(applicationContext, repo, settings).exportPass()
            if (again) Result.retry() else Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            Result.retry()
        }
    }

    companion object {
        fun schedule(context: Context) {
            WorkManager.getInstance(context).enqueueUniqueWork(
                "health-connect-local-export", ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<HealthWorker>()
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 2, TimeUnit.MINUTES)
                    .build(),
            )
        }
    }
}
