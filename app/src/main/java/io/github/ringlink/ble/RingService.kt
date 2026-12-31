package io.github.ringlink.ble

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import io.github.ringlink.L
import io.github.ringlink.data.Ring
import io.github.ringlink.data.RingDatabase
import io.github.ringlink.data.StepStore
import io.github.ringlink.weather.WeatherStore
import io.github.ringlink.widget.RingStatusWidget
import io.github.ringlink.data.RingRepository
import io.github.ringlink.data.Settings
import io.github.ringlink.health.HealthExporter
import io.github.ringlink.protocol.Descriptor
import io.github.ringlink.protocol.HistoryPage
import io.github.ringlink.protocol.PageReceipt
import io.github.ringlink.protocol.RingTransport
import io.github.ringlink.data.CollectionPolicy
import android.bluetooth.BluetoothManager
import android.os.BatteryManager
import android.os.SystemClock
import java.io.IOException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.flow.update
import io.github.ringlink.protocol.Opcodes
import io.github.ringlink.protocol.LiveMeasurement
import io.github.ringlink.protocol.LiveMode
import io.github.ringlink.protocol.RecordSink
import io.github.ringlink.protocol.RingClock
import io.github.ringlink.protocol.SyncSession
import io.github.ringlink.trigger.BurstLimiter
import io.github.ringlink.trigger.CallMonitor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * Holds a live connection to every configured ring.
 *
 * Several rings at once is the point, not a curiosity: one charges while the other is worn, and the
 * user swaps when the worn one runs low. Android is happy to hold multiple GATT links, so all of
 * them stay connected and a notification buzzes whichever ring is actually on a finger.
 *
 * Runs as a `connectedDevice` foreground service — the one Bluetooth-relevant service type with no
 * runtime cap and no restriction on starting from boot.
 */
class RingService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + CoroutineExceptionHandler { _, e ->
        L.w("Ring operation stopped: ${e.javaClass.simpleName}")
        if (!stopped) state.update { it.copy(status = "Operation interrupted. Check the connection.") }
    })
    @Volatile private var stopped = false
    private val policy by lazy { CollectionPolicy(this) }
    private fun enabled() = !stopped && hasBluetooth(this) && policy.canConnect()
    private fun collecting() = !stopped && hasBluetooth(this) && policy.canCollect()
    private fun allowed(address: String) = collecting() && settings.rings.any { it.address == address }
    private val outcomes by lazy { OutcomeStore(this) }
    private val phoneDrain = DrainMeter()
    private val ringDrain = ConcurrentHashMap<String, DrainMeter>()
    private val attempts = ConcurrentHashMap<String, RingOutcome>()
    private fun outcome(address: String) = attempts.getOrPut(address) { outcomes.load(address) }
    private val checks = java.util.concurrent.atomic.AtomicInteger()
    private val gapCounts = ConcurrentHashMap<String, Int>()
    private val gapOpen = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var held = false
    private fun halt() {
        stopped = true
        scope.cancel()
        dropAllLinks()
        state.update { it.copy(syncing = false, measuring = null, status = "Disconnected") }
    }

    @Synchronized private fun changeOutcome(address: String, transform: (RingOutcome) -> RingOutcome) {
        val current = attempts.compute(address) { _, prev -> transform(prev ?: outcomes.load(address)) } ?: return
        outcomes.save(address, current)
        updateRing(address) { it.copy(sync = current) }
    }
    private lateinit var settings: Settings
    private lateinit var repo: RingRepository
    private lateinit var exporter: HealthExporter
    private lateinit var clock: RingClock

    private val clients = ConcurrentHashMap<String, RingBleClient>()
    private val connectLocks = ConcurrentHashMap<String, Mutex>()
    private val idleJobs = ConcurrentHashMap<String, Job>()
    private val notificationBurst = BurstLimiter()
    private val chargerWatch = ChargerWatch()
    private val lastDescriptorAt = ConcurrentHashMap<String, Long>()
    private val lastWakeAt = ConcurrentHashMap<String, Long>()
    private val manualSync = Mutex()
    private val syncing = Mutex()
    private val measuring = Mutex()
    private var watchdogJob: Job? = null
    /** The ring a sync session is running on, if any. */
    @Volatile private var sessionRing: String? = null
    private val lastRssiAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val lastStateRequestAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val noticeKeys = java.util.concurrent.ConcurrentHashMap<String, String>()
    private var settleJob: Job? = null

    /** What the phone itself notices that makes a fresh look at the rings worthwhile. */
    private val phoneEvents = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                    refreshStatus("screen")
                    RingStatusWidget.request(context)
                }
            }
        }
    }

    // Bluetooth broadcasts can originate in a privileged component with a different UID.
    // Never trust an intent extra to decide whether to start or tear down a link.
    private val adapterEvents = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            val actual = runCatching { getSystemService(BluetoothManager::class.java)?.adapter?.state }.getOrNull()
            when (actual) {
                BluetoothAdapter.STATE_ON -> if (collecting()) scope.launch { connectAll() }
                BluetoothAdapter.STATE_OFF, BluetoothAdapter.STATE_TURNING_OFF, null -> dropAllLinks()
            }
        }
    }
    private val stepStore by lazy { StepStore(RingDatabase.get(this).dao(), settings) }
    private var callMonitor: CallMonitor? = null
    private var callAlertJob: Job? = null
    private var notificationStarted = false
    @Volatile private var notificationContent: Pair<String, String>? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        settings = Settings(this)
        repo = RingRepository(RingDatabase.get(this).dao())
        exporter = HealthExporter(this, repo, settings)
        clock = RingClock(settings.epochAnchor, settings.epochCalibrated)
        if (!enabled()) {
            stopped = true
            stopSelf()
            return
        }
        try {
            startForegroundNotification()
        } catch (e: RuntimeException) {
            stopped = true
            RecoveryNotice.show(this)
            stopSelf()
            return
        }
        instance = this
        RecoveryNotice.clear(this)
        publishRings()
        val phoneFilter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        val adapterFilter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(adapterEvents, adapterFilter, Context.RECEIVER_EXPORTED)
            registerReceiver(phoneEvents, phoneFilter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(adapterEvents, adapterFilter)
            registerReceiver(phoneEvents, phoneFilter)
        }
        scope.launch { restoreCaseHistory() }
        WeatherStore.enabled = settings.weatherEnabled
        scope.launch { runCatching { WeatherStore(RingDatabase.get(this@RingService).dao()).warm() } }
    }

    private fun refreshCallMonitor() {
        if (!collecting() || !settings.buzzOnCalls ||
            checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED
        ) {
            stopCallAlert()
            callMonitor?.stop()
            callMonitor = null
            return
        }
        if (callMonitor == null) {
            callMonitor = CallMonitor(
                context = this,
                onRingingStarted = { startCallAlert() },
                onRingingStopped = { stopCallAlert() },
            ).also { it.start() }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!enabled() || settings.rings.isEmpty() || intent?.action == ACTION_STOP) {
            halt()
            stopSelf()
            return START_NOT_STICKY
        }
        startWatchdog()
        refreshCallMonitor()
        if (!collecting()) {
            protectSleep()
            return START_STICKY
        }
        held = false
        reconcileLinks()
        when (intent?.action) {
            ACTION_RETRY -> scope.launch {
                clients.values.forEach { it.retryNow() }
                connectAll()
            }
            ACTION_SYNC -> scope.launch {
                if (!manualSync.tryLock()) return@launch
                try {
                    syncAll(force = true)
                } finally {
                    manualSync.unlock()
                }
            }
            ACTION_BUZZ -> {
                val key = intent.getStringExtra(EXTRA_KEY)
                scope.launch { buzz(key) }
            }
            ACTION_REEXPORT, ACTION_EXPORT_HISTORY -> scope.launch { exportPending() }
            ACTION_MEASURE -> {
                val mode = if (intent.getStringExtra(EXTRA_MODE) == MODE_SPO2) {
                    LiveMode.SPO2
                } else {
                    LiveMode.HEART_RATE
                }
                scope.launch { measureNow(mode) }
            }
            ACTION_FIND -> scope.launch { findRing() }
            ACTION_REFRESH -> scope.launch {
                connectAll()
                refreshStatus("started to refresh")
            }
            else -> scope.launch { connectAll() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        stopped = true
        runCatching { unregisterReceiver(adapterEvents) }
        runCatching { unregisterReceiver(phoneEvents) }
        instance = null
        // No ring is heard once the service is gone; the widget should not say otherwise.
        RingStatusWidget.request(applicationContext)
        idleJobs.values.forEach { it.cancel() }
        watchdogJob?.cancel()
        callAlertJob?.cancel()
        callMonitor?.stop()
        clients.values.forEach { it.disconnect() }
        scope.cancel()
        super.onDestroy()
    }

    // --- connections ------------------------------------------------------------------------------

    private fun clientFor(address: String): RingBleClient =
        clients.getOrPut(address) {
            RingBleClient(this, { outcome(address).useCompatibility }) { allowed(address) }.apply {
                onChange = { next ->
                    if (next != LinkPhase.READY) idleJobs.remove(address)?.cancel()
                    if (next == LinkPhase.READY || next == LinkPhase.BACKOFF || next == LinkPhase.DISCONNECTED) {
                        changeOutcome(address) {
                            it.copy(
                                connectedAt = if (next == LinkPhase.READY) System.currentTimeMillis() else it.connectedAt,
                                authenticated = false,
                            )
                        }
                    }
                    updateRing(address) {
                        it.copy(connected = next == LinkPhase.READY, phase = next, recovery = issue,
                            sync = it.sync.copy(authenticated = false))
                    }
                }
                onReady = { scope.launch { onRingReady(address) } }
            }
        }

    private fun reconcileLinks() {
        val active = settings.rings.map { it.address }.toSet()
        clients.keys.filterNot { it in active }.forEach { clients.remove(it)?.disconnect() }
        state.update { current -> current.copy(rings = current.rings.filter { it.address in active }) }
    }

    private fun protectSleep() {
        if (!held) {
            held = true
            stopCallAlert()
            dropAllLinks()
        }
        state.update { it.copy(status = "Sleep protection active", measuring = null) }
    }

    /**
     * Bluetooth going off takes every link and pending background connect with it, without
     * necessarily saying so. Closed here, so that turning it back on starts them afresh; a client
     * still believing in its background connect would wait for it forever.
     */
    private fun dropAllLinks() {
        L.i("Bluetooth is going off")
        clients.forEach { (address, client) ->
            client.disconnect()
            idleJobs.remove(address)?.cancel()
            updateRing(address) { it.copy(connected = false) }
        }
    }

    private suspend fun connectAll() {
        settings.rings.forEach { ring -> ensureConnected(ring.address) }
    }

    private suspend fun ensureConnected(address: String): Boolean {
        if (!allowed(address)) return false
        val client = clientFor(address)
        if (client.isConnected) return true

        val lock = connectLocks.getOrPut(address) { Mutex() }
        return lock.withLock {
            if (!allowed(address)) return@withLock false
            client.isConnected || client.connect(address)
        }
    }

    /**
     * While not syncing, someone has to answer the ring: it sends a heartbeat every ~2.5 min and a
     * descriptor every ~30-60 s. Left unanswered the link goes stale and frames pile up.
     */
    private fun startIdleLoop(address: String) {
        if (!allowed(address) || !clientFor(address).isConnected) return
        idleJobs.remove(address)?.cancel()
        val client = clientFor(address)
        idleJobs[address] = scope.launch {
            val stream = client.stream(reset = false)
            while (isActive && client.current(stream)) {
                val frame = stream.incoming.receiveCatching().getOrNull() ?: return@launch
                if (!client.current(stream)) return@launch
                if (frame.isEmpty()) continue
                when (frame[0].toInt() and 0xff) {
                    Opcodes.RESP_HEARTBEAT -> stream.write(Opcodes.HEARTBEAT_ACK)
                    Opcodes.RESP_DESCRIPTOR_QUERY, Opcodes.RESP_DESCRIPTOR_FETCH ->
                        Descriptor.parse(frame)?.let { handleDescriptor(address, it) }
                }
            }
        }
    }

    /**
     * Warn once per discharge that a ring is running low.
     *
     * A ring that dies stops recording, and the gap is not recoverable afterwards — so this is worth
     * interrupting for. The flag is cleared when the ring goes on charge, which is what makes it a
     * once-per-discharge warning rather than a repeating nag.
     */
    private fun checkBattery(address: String, percent: Int, onCharger: Boolean) {
        val threshold = settings.lowBatteryPercent
        if (onCharger) {
            if (settings.lowBatteryWarned(address)) settings.setLowBatteryWarned(address, false)
            return
        }
        if (threshold <= 0 || percent > threshold) return
        if (settings.lowBatteryWarned(address)) return

        settings.setLowBatteryWarned(address, true)
        val name = settings.rings.firstOrNull { it.address == address }?.shortName ?: address
        L.i("low battery on $name: $percent%")
        notifyLowBattery(address, name, percent)
    }

    private fun notifyLowBattery(address: String, ringName: String, percent: Int) {
        // In the two-ring routine the useful thing to say is which ring to put on instead.
        val spare = state.value.rings.firstOrNull {
            it.address != address && it.connected && (it.battery ?: 0) >= SWAP_READY_PERCENT
        }
        val text = if (spare != null) {
            "Swap to ${spare.shortName} — it is at ${spare.battery}%."
        } else {
            "Charge it soon — a flat ring records nothing, and that gap cannot be recovered."
        }
        postRingNotice(KIND_LOW_BATTERY, address, "$ringName is at $percent%", text)
    }

    /**
     * Follow the charging case through the ring docked in it.
     *
     * The case has no radio; a docked ring reports its charge in descriptor byte 17. That is all
     * the "connection to the charger" there can be, so this is where it is turned into something
     * useful: remembering the case once the ring is out, and saying when the spare is ready or the
     * case is about to stop being able to charge it.
     */
    private fun watchCharger(address: String, d: Descriptor, charging: Boolean) {
        val casePercent = d.caseBatteryPercent
        if (casePercent != null) {
            updateRing(address) {
                it.copy(caseLastPercent = casePercent, caseLastSeenAt = System.currentTimeMillis())
            }
        }
        val name = settings.rings.firstOrNull { it.address == address }?.shortName ?: address
        // A notice is about a moment. Once that has passed — the ring taken off the charger, the
        // case plugged in — it would only go on saying something no longer true.
        val caseFine = casePercent != null &&
            (d.caseCharging || casePercent > ChargerWatch.DEFAULT_CASE_LOW_PERCENT)
        val noticeKey = "$charging|$caseFine"
        if (noticeKeys.put(address, noticeKey) != noticeKey) {
            if (!charging) cancelRingNotice(KIND_CHARGED, address)
            if (caseFine) cancelRingNotice(KIND_CASE_LOW, address)
        }
        val events = chargerWatch.update(
            ChargerWatch.Reading(
                ringId = address,
                battery = d.batteryPercent,
                charging = charging,
                casePercent = casePercent,
                casePluggedIn = d.caseCharging,
            ),
        )
        for (event in events) {
            when (event) {
                is ChargerWatch.Event.RingCharged -> {
                    L.i("$name charged to ${event.battery}%")
                    postRingNotice(KIND_CHARGED, address, "$name is charged", "Ready to swap onto your finger.")
                }
                is ChargerWatch.Event.CaseLow -> {
                    L.i("$name's case is at ${event.casePercent}%")
                    postRingNotice(
                        KIND_CASE_LOW,
                        address,
                        "$name's charging case is at ${event.casePercent}%",
                        "Plug the case in — when it runs flat it cannot charge the ring.",
                    )
                }
            }
        }
    }

    /** Pre-fill what was last known about each ring's case, so it shows before the ring is docked. */
    private suspend fun restoreCaseHistory() {
        for (ring in settings.rings) {
            val last = runCatching { repo.latestCaseReading(ring.address) }.getOrNull() ?: continue
            updateRing(ring.address) {
                it.copy(caseLastPercent = last.caseBattery, caseLastSeenAt = last.recordedAt)
            }
        }
    }

    /**
     * Post a notice about one ring.
     *
     * The id is derived from the kind and the ring with floorMod, so it is never negative and two
     * rings never overwrite each other's notice — the previous `hashCode() % 100` could do both.
     */
    private fun postRingNotice(kind: Int, address: String, title: String, text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(
                    BATTERY_CHANNEL_ID,
                    "Ring battery and charger",
                    NotificationManager.IMPORTANCE_DEFAULT,
                ),
            )
        }
        val notification = Notification.Builder(this, BATTERY_CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setAutoCancel(true)
            .build()
        runCatching { nm.notify(noticeId(kind, address), notification) }
    }

    private fun noticeId(kind: Int, address: String) =
        BATTERY_NOTIFICATION_ID + kind * 1000 + Math.floorMod(address.hashCode(), 1000)

    private fun cancelRingNotice(kind: Int, address: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        runCatching { nm.cancel(noticeId(kind, address)) }
    }

    /**
     * Everything that follows from one descriptor, whichever route it arrived by.
     *
     * Descriptors come both from the idle loop and in the middle of a sync. They used to take two
     * paths, and the sync path only stored them — so a reading that arrived during a sync never
     * reached the battery check or the charger watch.
     */
    private suspend fun handleDescriptor(address: String, d: Descriptor) {
        if (!allowed(address)) return
        val rssi = rssiFor(address)
        // A reading already taken off the link is stored even if the loop that took it is being
        // cancelled — by a sync starting, say — or it would simply be lost.
        val chargerChanged = withContext(NonCancellable) { repo.recordDescriptor(address, d, rssi) }
        val elapsed = SystemClock.elapsedRealtime()
        lastDescriptorAt[address] = elapsed
        gapOpen.remove(address)
        val manager = getSystemService(BatteryManager::class.java)
        val phoneRate = manager?.let {
            phoneDrain.sample(elapsed, it.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY), it.isCharging)
        }
        val charging = repo.isCharging(address)
        val ringRate = ringDrain.getOrPut(address) { DrainMeter() }.sample(elapsed, d.batteryPercent, charging)
        if (chargerChanged) onChargerChanged(address, charging)
        updateRing(address) {
            it.copy(
                metrics = it.metrics.copy(
                    phoneRate = phoneRate,
                    ringRate = ringRate,
                ),
                battery = d.batteryPercent,
                onCharger = charging,
                worn = repo.isWorn(address),
                skinTemp = d.skinTempA,
                caseBattery = d.caseBatteryPercent,
                caseCharging = d.caseCharging,
            )
        }
        checkBattery(address, d.batteryPercent, charging)
        watchCharger(address, d, charging)
    }

    /**
     * Ask every ring for its state now, instead of waiting for it to report.
     *
     * A ring on a finger reports only twice in two and a half minutes, so what the phone shows can
     * be well behind what has happened. This is what the moments that matter call: the screen
     * coming on, the app opening, the widget's refresh, a ring going on or off its charger.
     */
    fun refreshStatus(reason: String) {
        if (!collecting()) return
        L.d("status refresh: $reason")
        settings.rings.forEach { ring -> scope.launch { requestState(ring.address) } }
    }

    private suspend fun requestState(address: String) {
        // Either of these already has the link, and brings descriptors of its own.
        if (measuring.isLocked || syncing.isLocked || sessionRing == address) return
        if (!allowed(address)) return
        val now = SystemClock.elapsedRealtime()
        synchronized(lastStateRequestAt) {
            if (LinkPolicy.cached(now, lastDescriptorAt[address], lastStateRequestAt[address], policy.statusGapMs())) return
            lastStateRequestAt[address] = now
        }
        val client = clientFor(address)
        if (!client.isConnected) {
            if (!client.connecting) ensureConnected(address)
            return
        }
        val seenBefore = lastDescriptorAt[address]
        // Refused means the link is busy, or still being set up — which wakes the ring itself.
        if (!syncing.tryLock()) return
        try {
            if (measuring.isLocked || !client.writeOnce(Opcodes.FETCH)) return
        } finally {
            syncing.unlock()
        }
        // Answered as a descriptor, which the idle loop handles like any other: within a second on
        // both generations. A link that has not been authenticated yet needs a session first.
        delay(STATE_REPLY_WAIT_MS)
        if (lastDescriptorAt[address] == seenBefore) {
            L.d("no state from $address on request; opening a session")
            wakeTelemetry(address)
        }
    }

    /**
     * A ring went on or off its charger: the one moment rings are known to be changing hands.
     *
     * The other ring is usually moving the opposite way, so all of them are asked now, and again
     * over the next minutes while the finger warms the one just put on.
     */
    private fun onChargerChanged(address: String, charging: Boolean) {
        L.i("$address ${if (charging) "went on" else "came off"} its charger")
        settleJob?.cancel()
        settleJob = scope.launch {
            for (wait in SETTLE_REQUESTS_MS) {
                delay(wait)
                refreshStatus("charger change")
            }
        }
    }

    /**
     * The radio signal strength, sampled at most once per configured gap and never while a
     * session — a sync or a measurement — owns the link: it is a GATT operation of its own, and the
     * session's writes come first.
     */
    private suspend fun rssiFor(address: String): Int? {
        if (sessionRing == address || measuring.isLocked || syncing.isLocked) return null
        if (!allowed(address) || policy.rssiGapMs() == Long.MAX_VALUE) return null
        val now = SystemClock.elapsedRealtime()
        val last = lastRssiAt[address]
        if (last != null && now - last < policy.rssiGapMs()) return null
        lastRssiAt[address] = now
        return try {
            clientFor(address).readRssi()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Everything a fresh connection needs, however it came about.
     *
     * This used to run only after a direct connect. A ring that came back through the background
     * connect — most of the time, since the ring advertises only in short windows — got the idle
     * loop and nothing else, so its battery, temperature and case stayed blank until the watchdog
     * noticed the silence.
     */
    private suspend fun onRingReady(address: String) {
        if (!allowed(address)) return
        val client = clientFor(address)
        if (shouldAutoSync(address) && !syncing.isLocked) syncAll(force = false)
        if (!allowed(address) || !client.isConnected) return
        if (sessionRing != address && !measuring.isLocked && idleJobs[address]?.isActive != true) {
            readInfo(address)
            if (sessionRing != address && !measuring.isLocked) {
                lastWakeAt.remove(address)
                wakeTelemetry(address)
                if (!syncing.isLocked && !measuring.isLocked && idleJobs[address]?.isActive != true) startIdleLoop(address)
            }
        }
    }

    private suspend fun readInfo(address: String) {
        clientFor(address).readDeviceInfo()?.let { info -> updateRing(address) { it.copy(info = info) } }
    }

    /** The ring's sink for a sync, with descriptors routed through [handleDescriptor]. */
    private fun liveSink(address: String): RecordSink {
        val base = repo.sinkFor(address)
        return object : RecordSink by base {
            override suspend fun onDescriptor(descriptor: Descriptor) = handleDescriptor(address, descriptor)

            override suspend fun commitPage(page: HistoryPage): PageReceipt {
                val receipt = base.commitPage(page)
                page.epochs.minOfOrNull { it.counter }?.let { settings.notePulseEpochs(address, it) }
                return receipt
            }
        }
    }

    /**
     * Get the ring reporting its state — battery, temperature, charging, and the case.
     *
     * A connection on its own is not enough. On a Gen 3 the ring sends no descriptor at all until a
     * session is open. Never fall back to a destructive sync on a telemetry failure.
     */
    private suspend fun wakeTelemetry(address: String) {
        if (!allowed(address) || measuring.isLocked) return
        val now = SystemClock.elapsedRealtime()
        val last = lastWakeAt[address]
        if (last != null && now - last < LinkPolicy.staleMs(policy.statusGapMs())) return
        if (!syncing.tryLock()) return
        if (measuring.isLocked) {
            // Started between the check above and the lock; it owns the link now.
            syncing.unlock()
            return
        }
        lastWakeAt[address] = now
        try {
            val client = clientFor(address)
            if (!client.isConnected) return
            idleJobs.remove(address)?.cancelAndJoin()
            val stream = client.stream()
            val session = SyncSession(address, stream, liveSink(address), clock)
            val failure = session.openSession()
            if (failure != null) {
                changeOutcome(address) { it.copy(authenticated = false) }
                updateRing(address) { it.copy(recovery = failure.detail) }
                L.w(failure.detail)
                return
            }
            if (!client.current(stream)) return
            changeOutcome(address) { it.copy(authenticated = true) }
            // 07 first: measured on a Gen 3 (FR05.010), d0 drew no answer in 6 s while 07 brought a
            // descriptor within a second. d0 stays as the fallback, being what other firmware is
            // documented to answer.
            for ((label, request) in listOf("07" to Opcodes.FETCH, "d0" to Opcodes.STATUS_QUERY)) {
                stream.write(request)
                val d = awaitDescriptor(stream, TELEMETRY_WAIT_MS)
                if (d != null) {
                    handleDescriptor(address, d)
                    updateRing(address) { it.copy(recovery = null) }
                    L.i("telemetry flowing for $address after $label")
                    return
                }
            }
            updateRing(address) { it.copy(recovery = "No telemetry response") }
        } finally {
            // Restarted before the lock goes, so a sync queued on it finds the loop to stop; and not
            // at all under a measurement, which would lose its frames to it.
            if (!measuring.isLocked) startIdleLoop(address)
            syncing.unlock()
        }
    }

    /** Wait for a descriptor, answering heartbeats meanwhile so the link stays healthy. */
    private suspend fun awaitDescriptor(stream: RingTransport, timeoutMs: Long): Descriptor? =
        withTimeoutOrNull(timeoutMs) {
            while (true) {
                val frame = stream.incoming.receive()
                if (frame.isEmpty()) continue
                when (frame[0].toInt() and 0xff) {
                    Opcodes.RESP_HEARTBEAT -> stream.write(Opcodes.HEARTBEAT_ACK)
                    Opcodes.RESP_DESCRIPTOR_QUERY, Opcodes.RESP_DESCRIPTOR_FETCH ->
                        Descriptor.parse(frame)?.let { return@withTimeoutOrNull it }
                }
            }
            @Suppress("UNREACHABLE_CODE")
            null
        }

    private fun startWatchdog() {
        if (watchdogJob?.isActive == true) return
        watchdogJob = scope.launch {
            while (isActive) {
                delay(LinkPolicy.watchMs(clients.values.any { !it.isConnected }, collecting(), policy.statusGapMs()))
                try {
                    if (!enabled() || settings.rings.isEmpty()) {
                        halt()
                        stopSelf()
                        return@launch
                    }
                    if (!collecting()) {
                        protectSleep()
                        continue
                    }
                    val catchUp = held
                    held = false
                    if (catchUp) refreshCallMonitor()
                    if (measuring.isLocked || syncing.isLocked) continue
                    checks.incrementAndGet()
                    reconcileLinks()
                    val now = SystemClock.elapsedRealtime()
                    val stale = LinkPolicy.staleMs(policy.statusGapMs())
                    for (ring in settings.rings) {
                        val address = ring.address
                        val client = clientFor(address)
                        client.checkSetup()
                        val last = lastDescriptorAt[address]
                        if (last != null && now - last > stale && gapOpen.add(address)) {
                            gapCounts.merge(address, 1, Int::plus)
                        }
                        if (!client.isConnected && !client.connecting) ensureConnected(address)
                        if (client.isConnected && !syncing.isLocked &&
                            (last == null || now - last > stale) && !shouldAutoSync(address)
                        ) wakeTelemetry(address)
                        updateRing(address) { it }
                    }
                    if (catchUp || settings.rings.any { shouldAutoSync(it.address) }) syncAll(force = false)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    L.w("Recovery check interrupted: ${e.javaClass.simpleName}")
                }
            }
        }
    }

    // --- actions ---------------------------------------------------------------------------------

    /**
     * Keep buzzing for as long as the phone rings.
     *
     * A notification is a fact to be told once; a ringing phone is a thing waiting to be answered,
     * and the ring is often the only part of it the wearer can feel. So this repeats until the call
     * is picked up or gives up, rather than announcing itself once and leaving.
     *
     * It is bounded anyway: no real call rings past [MAX_CALL_ALERT_MS], and if the end of the call
     * were ever missed the ring must not be left buzzing indefinitely.
     */
    private fun startCallAlert() {
        callAlertJob?.cancel()
        callAlertJob = scope.launch {
            val until = System.currentTimeMillis() + MAX_CALL_ALERT_MS
            while (isActive && System.currentTimeMillis() < until) {
                buzz(null, BuzzPattern.CALL)
                delay(CALL_ALERT_INTERVAL_MS)
            }
        }
    }

    private fun stopCallAlert() {
        callAlertJob?.cancel()
        callAlertJob = null
    }

    /**
     * How an alert feels on the finger.
     *
     * Built from repeats of the one vibrate command verified on this hardware rather than from the
     * protocol's pattern byte, of which only 0x01 has been confirmed here. Repetition is
     * distinguishable on a finger and cannot misfire on a ring whose firmware reads that byte
     * differently.
     */
    enum class BuzzPattern(val pulses: Int) { NOTIFICATION(1), CALL(3), REMINDER(2) }

    private fun alertsAllowed() = collecting() && !measuring.isLocked && !syncing.isLocked &&
        getSystemService(NotificationManager::class.java)?.currentInterruptionFilter ==
            NotificationManager.INTERRUPTION_FILTER_ALL

    private val alertLock = Mutex()

    /** Alerts are ephemeral. Never reconnect, wait for a history drain or choose an unworn spare. */
    suspend fun buzz(
        key: String?,
        pattern: BuzzPattern = BuzzPattern.NOTIFICATION,
        valid: () -> Boolean = { true },
    ): Boolean {
        if (!alertsAllowed() || !alertLock.tryLock()) return false
        try {
            val start = SystemClock.elapsedRealtime()
            if (key != null && !notificationBurst.allows(start)) return false
            val preference = when (pattern) {
                BuzzPattern.CALL -> "calls"
                BuzzPattern.NOTIFICATION -> "alerts"
                BuzzPattern.REMINDER -> "reminders"
            }
            val pulses = getSharedPreferences("haptics", MODE_PRIVATE)
                .getInt(preference, pattern.pulses).coerceIn(1, 3)
            for (ring in settings.rings) {
                val client = clients[ring.address] ?: continue
                if (!ring.canVibrate || !client.isConnected) continue
                fun permitted() = valid() && alertsAllowed() &&
                    (pattern != BuzzPattern.CALL || settings.buzzOnCalls) &&
                    SystemClock.elapsedRealtime() - start in 0 until STALE_BUZZ_MS &&
                    repo.isWornNow(ring.address) && state.value.ringOrNull(ring.address)?.onCharger == false
                if (!permitted()) continue
                repeat(pulses) { pulse ->
                    if (!client.writeOnce(Opcodes.VIBRATE, ::permitted)) return false
                    if (pulse == 0) {
                        if (key != null) notificationBurst.spend()
                        val elapsed = SystemClock.elapsedRealtime() - start
                        updateRing(ring.address) { it.copy(metrics = it.metrics.copy(buzzMs = elapsed)) }
                    }
                    if (pulse < pulses - 1) delay(280L)
                }
                return true
            }
            return false
        } finally {
            alertLock.unlock()
        }
    }

    private fun shouldAutoSync(address: String): Boolean =
        allowed(address) && outcome(address).due(System.currentTimeMillis(), policy.intervalMs())

    /** The routine, reconnect, widget and user paths all use the same policy. Force bypasses only cadence. */
    suspend fun syncAll(force: Boolean) {
        if (!collecting()) return
        // A foreground refresh can own the link when the user taps Retry.
        if (force) syncing.lock() else if (!syncing.tryLock()) return
        try {
            if (measuring.isLocked || !collecting()) return
            val rings = settings.rings.filter { force || shouldAutoSync(it.address) }
            if (rings.isEmpty()) return
            state.update { it.copy(syncing = true, status = "Syncing…") }
            val results = mutableListOf<Pair<Ring, RingOutcome>>()
            for (ring in rings) {
                if (!allowed(ring.address)) break
                syncOne(ring, force)
                results += ring to outcome(ring.address)
            }
            if (results.isEmpty()) return
            val all = settings.rings.map { outcome(it.address) }
            if (all.isNotEmpty() && all.all { it.successAt > 0L && it.failure == null }) {
                settings.lastSyncAt = all.minOf { it.successAt }
            }
            state.update { current ->
                current.copy(
                    status = results.joinToString("\n") { (ring, result) -> "${ring.shortName} · ${result.summary()}" },
                    lastSyncAt = settings.lastSyncAt,
                )
            }
            if (clock.isCalibrated()) rederivePending()
            if (settings.exportToHealthConnect && clock.isCalibrated() &&
                results.any { (_, result) -> result.failure == null || result.partial }
            ) exportPending(manual = false)
        } finally {
            state.update { it.copy(syncing = false) }
            syncing.unlock()
        }
    }

    /**
     * Re-judge the quarters that new epochs cover, by their pulse.
     *
     * After the rings' sessions, when their links are attended again — it can wait on a rebuild
     * holding the step store. What is pending is kept in settings until done, so a sync cut short
     * leaves it for the next.
     */
    private suspend fun rederivePending() {
        for (ring in settings.rings) {
            val counter = settings.pendingRederive(ring.address) ?: continue
            // Back far enough for an epoch's reach, the wear held across unsure readings, and the
            // quarter the epoch falls in.
            val from = clock.toEpochMillis(counter) - REDERIVE_MARGIN_MS
            try {
                stepStore.rederive(ring.address, from)
                settings.clearRederive(ring.address, counter)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                L.e("step quarters not re-derived for ${ring.shortName}", e)
            }
        }
    }

    private suspend fun updatePending(address: String) {
        try {
            val count = exporter.pendingCountForRing(address)
            changeOutcome(address) { it.copy(pending = count) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            changeOutcome(address) { it.copy(pending = null) }
        }
    }

    private suspend fun exportPending(manual: Boolean = true) {
        if (!settings.exportToHealthConnect || !clock.isCalibrated()) {
            if (manual) state.update { it.copy(status = "Check time verification and export permissions") }
            return
        }
        try {
            val n = exporter.exportAllPending(clock)
            if (manual) state.update { it.copy(status = "Exported $n local records") }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            state.update { it.copy(status = "Local readings saved. Check Health Connect and retry export.") }
        }
        settings.rings.forEach { updatePending(it.address) }
    }

    private suspend fun syncOne(ring: Ring, manual: Boolean) {
        val address = ring.address
        val client = clientFor(address)
        var error: String? = "Interrupted"
        var vitals = 0
        var sport = 0
        var sample = 0L
        var partialData = false
        sessionRing = address
        changeOutcome(address) { it.copy(attemptedAt = System.currentTimeMillis(), authenticated = false) }
        try {
            // Only a user retry after an initial timeout replaces a live link.
            // Keep the normal consent, sleep and per-device checks on both sides.
            if (allowed(address) && outcome(address).rebuildForRetry(manual, client.isConnected)) {
                idleJobs.remove(address)?.cancelAndJoin()
                client.disconnect()
                delay(750)
            }
            if (!ensureConnected(address)) {
                error = client.issue ?: if (client.connecting) "Waiting for the ring" else "Ring unreachable"
                return
            }
            idleJobs.remove(address)?.cancelAndJoin()
            updateRing(address) { it.copy(phase = LinkPhase.SYNCING) }
            readInfo(address)
            val stream = client.stream()
            if (client.usingCompatibility) {
                changeOutcome(address) { it.copy(compatibility = true) }
            }
            val session = SyncSession(address, stream, liveSink(address), clock,
                firmware = state.value.ringOrNull(address)?.info?.firmware)
            val failure = session.openSession()
            if (failure != null) {
                error = failure.detail
                return
            }
            if (!client.current(stream)) return
            changeOutcome(address) { it.copy(authenticated = true) }
            val before = clock.epoch()
            val stats = session.syncHistory()
            vitals = stats.epochs
            sport = stats.sportIntervals
            partialData = stats.pages > 0 || stats.quarantinedPages > 0
            settings.epochAnchor = clock.epoch()
            settings.epochCalibrated = clock.isCalibrated()
            if (clock.epoch() != before) settings.invalidateStepQuarters()
            if (stats.newestCounter > 0 && clock.isCalibrated()) {
                val timestamp = clock.toEpochMillis(stats.newestCounter)
                if (timestamp in 1L..System.currentTimeMillis()) sample = timestamp
            }
            error = when {
                !client.current(stream) -> client.issue ?: "Link interrupted or paused"
                !stats.complete -> stats.failure ?: "Incomplete history"
                else -> null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            error = client.issue ?: "Bluetooth transfer interrupted"
        } catch (_: Exception) {
            error = "Collection failed. Check phone storage and permissions."
        } finally {
            sessionRing = null
            changeOutcome(address) { it.finish(System.currentTimeMillis(), error, vitals, sport, sample, partialData) }
            updateRing(address) { it.copy(phase = client.phase) }
            if (client.isConnected && allowed(address)) startIdleLoop(address)
        }
    }

    /**
     * Take a reading right now, the way the vendor app's "measure" button does.
     *
     * The measurement owns the link while it runs — one consumer per frame channel — so the idle
     * loop is stopped first and restarted afterwards, exactly as a sync does. Only a worn ring is
     * measured: a ring in its charger has no finger against the sensor and would report nothing.
     */
    suspend fun measureNow(mode: LiveMode) {
        if (!collecting()) return
        val ring = settings.rings.firstOrNull { r ->
            clientFor(r.address).isConnected && state.value.ringOrNull(r.address)?.onCharger != true
        } ?: settings.rings.firstOrNull { clientFor(it.address).isConnected }

        if (ring == null) {
            state.value = state.value.copy(measuring = null, status = "No ring connected")
            return
        }
        if (!measuring.tryLock()) {
            L.d("measurement already running")
            return
        }
        try {
            // A wake or sync has the link; two conversations on one channel would ruin both.
            if (syncing.isLocked) {
                state.value = state.value.copy(status = "Waiting for the ring…")
                val free = withTimeoutOrNull(MEASURE_WAIT_MS) { syncing.withLock { true } }
                if (free != true) {
                    state.value = state.value.copy(status = "The ring is syncing — try again shortly")
                    return
                }
            }
            val client = clientFor(ring.address)
            idleJobs.remove(ring.address)?.cancelAndJoin()
            state.value = state.value.copy(
                measuring = Measuring(mode, ring.shortName, null, 0),
                status = "Measuring ${mode.label.lowercase()}…",
            )
            L.i("live ${mode.name} measurement on ${ring.shortName}")

            val stream = client.stream()
            val result = LiveMeasurement(stream).measure(
                mode = mode,
                stillConnected = { client.current(stream) },
            ) { sample ->
                state.value = state.value.copy(
                    measuring = Measuring(mode, ring.shortName, sample.value, sample.elapsedSeconds),
                )
            }

            state.value = state.value.copy(
                measuring = null,
                lastMeasurement = result?.let { LastMeasurement(mode, it, System.currentTimeMillis()) }
                    ?: state.value.lastMeasurement,
                status = if (result != null) {
                    "${mode.label}: $result${if (mode == LiveMode.SPO2) "%" else " bpm"}"
                } else {
                    "No reading — make sure the ring is snug on your finger"
                },
            )
            L.i("live ${mode.name} result=$result")
        } finally {
            state.update { it.copy(measuring = null) }
            measuring.unlock()
            startIdleLoop(ring.address)
        }
    }

    /**
     * Blink every connected ring's locator LED, to find one that has been put down somewhere.
     *
     * Deliberately not restricted to worn rings: a ring you are looking for is by definition not on
     * your finger.
     */
    suspend fun findRing() {
        if (!collecting()) return
        val connected = settings.rings.filter { clientFor(it.address).isConnected }
        if (connected.isEmpty()) {
            state.value = state.value.copy(status = "No ring connected")
            return
        }
        state.value = state.value.copy(status = "Blinking ${connected.size} ring(s)…")
        repeat(FIND_BLINKS) {
            connected.forEach { ring ->
                val client = clientFor(ring.address)
                client.writeReliably(Opcodes.LED_ON)
                // Gen 3 can buzz as well; on a ring without a motor the light is the whole signal.
                if (ring.canVibrate) client.writeReliably(Opcodes.VIBRATE)
            }
            delay(FIND_ON_MS)
            connected.forEach { clientFor(it.address).writeReliably(Opcodes.LED_OFF) }
            delay(FIND_OFF_MS)
        }
        state.value = state.value.copy(status = "Connected")
    }

    // --- state ------------------------------------------------------------------------------------

    /**
     * Rebuild the published ring list.
     *
     * Connection flags start false: the state flow is static and outlives the service, so carrying
     * the old values over would show a ring as connected when the process has just restarted and
     * holds no link at all.
     */
    private fun publishRings() {
        state.value = State(
            lastSyncAt = settings.lastSyncAt,
            rings = settings.rings.map { r ->
                val known = state.value.ringOrNull(r.address)
                RingState(r.address, r.name, connected = false, battery = known?.battery, sync = outcome(r.address))
            },
        )
        updateNotification()
        RingStatusWidget.request(this)
    }

    private fun updateRing(address: String, transform: (RingState) -> RingState) {
        if (settings.rings.none { it.address == address }) return
        val client = clients[address]
        state.update { current ->
            val existing = current.ringOrNull(address)
                ?: RingState(address, settings.rings.firstOrNull { it.address == address }?.name ?: address, sync = outcome(address))
            val changed = transform(existing)
            val result = changed.copy(metrics = changed.metrics.copy(
                mtu = client?.negotiatedMtu, requests = client?.requests?.get() ?: 0, retries = client?.retries?.get() ?: 0,
                dropped = client?.drops?.get() ?: 0, wakeups = checks.get(), gaps = gapCounts[address] ?: 0,
            ))
            current.copy(rings = (current.rings.filterNot { it.address == address } + result).sortedBy { it.address })
        }
        updateNotification()
        RingStatusWidget.request(this)
    }

    private fun startForegroundNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Ring connection", NotificationManager.IMPORTANCE_MIN)
                    .apply { setShowBadge(false) },
            )
        }
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIFICATION_ID,
                buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
        } else {
            startForeground(NOTIFICATION_ID, buildNotification())
        }
    }

    /**
     * Keep the ongoing notification honest about what is actually reachable.
     *
     * This notification has to exist anyway — a foreground service requires one — so it may as well
     * be the status display. A ring that has quietly dropped off is otherwise invisible until a
     * notification fails to reach it, which is exactly the wrong moment to find out.
     */
    @Synchronized private fun updateNotification() {
        if (!notificationStarted || stopped) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val previous = notificationContent
        val notice = buildNotification()
        if (previous != notificationContent) runCatching { nm.notify(NOTIFICATION_ID, notice) }
    }

    private fun buildNotification(): Notification {
        notificationStarted = true
        val rings = state.value.rings
        val unreachable = rings.filter { !it.connected }

        val title = when {
            !collecting() -> "Collection paused"
            rings.any { it.sync.failures >= 3 } -> "Sync delayed. Check RingLink"
            rings.isEmpty() -> "No ring configured"
            unreachable.isEmpty() -> "Rings connected"
            unreachable.size == rings.size -> "Ring unreachable"
            else -> "${unreachable.joinToString(", ") { it.shortName }} unreachable"
        }

        val detail = rings.joinToString(" · ") { ring ->
            val charge = ring.battery?.let { "$it%" }
            // Charging state only becomes known once the ring sends a descriptor, so until then
            // say nothing about it rather than asserting "worn" on no evidence.
            val where = when {
                !ring.connected -> "offline"
                ring.onCharger -> "charging"
                ring.battery == null -> "connected"
                ring.worn -> "worn"
                else -> "off finger"
            }
            listOfNotNull(ring.shortName, charge, where).joinToString(" ")
        }

        notificationContent = title to detail
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(detail.ifEmpty { "Open RingLink to add a ring" })
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    data class RingState(
        val address: String,
        val name: String,
        val connected: Boolean = false,
        val battery: Int? = null,
        val onCharger: Boolean = false,
        /** Judged from temperature, steps and the surroundings, not stated by the ring — see WearRules. */
        val worn: Boolean = false,
        val skinTemp: Double? = null,
        val info: DeviceInfo? = null,
        val caseBattery: Int? = null,
        val caseCharging: Boolean = false,
        /** The case's charge the last time this ring sat in it, kept after the ring is taken out. */
        val caseLastPercent: Int? = null,
        val caseLastSeenAt: Long? = null,
        val phase: LinkPhase = LinkPhase.DISCONNECTED,
        val sync: RingOutcome = RingOutcome(),
        val metrics: LinkMetrics = LinkMetrics(),
        val recovery: String? = null,
    ) {
        /** In the case right now, as opposed to merely remembered. */
        val docked: Boolean get() = caseBattery != null
        val shortName: String get() = name.substringAfterLast('-', name)
        val canVibrate: Boolean get() = Ring(address, name).canVibrate
    }

    /** A measurement in flight, so the UI can show the value settling. */
    data class Measuring(
        val mode: LiveMode,
        val ringName: String,
        val latest: Int?,
        val elapsedSeconds: Int,
    )

    data class LastMeasurement(val mode: LiveMode, val value: Int, val at: Long)

    data class State(
        val rings: List<RingState> = emptyList(),
        val measuring: Measuring? = null,
        val lastMeasurement: LastMeasurement? = null,
        val syncing: Boolean = false,
        val status: String = "Idle",
        val lastSyncAt: Long = 0,
    ) {
        fun ringOrNull(address: String) = rings.firstOrNull { it.address == address }
    }

    companion object {
        const val ACTION_RETRY = "io.github.ringlink.RETRY"
        const val ACTION_SYNC = "io.github.ringlink.SYNC"
        const val ACTION_REFRESH = "io.github.ringlink.REFRESH"
        const val ACTION_BUZZ = "io.github.ringlink.BUZZ"
        const val ACTION_STOP = "io.github.ringlink.STOP"
        const val ACTION_REEXPORT = "io.github.ringlink.REEXPORT"
        const val ACTION_EXPORT_HISTORY = "io.github.ringlink.EXPORT_HISTORY"
        const val ACTION_MEASURE = "io.github.ringlink.MEASURE"
        const val ACTION_FIND = "io.github.ringlink.FIND"
        const val EXTRA_MODE = "mode"
        const val MODE_SPO2 = "spo2"
        const val EXTRA_KEY = "key"

        private const val CHANNEL_ID = "ring_link"
        private const val NOTIFICATION_ID = 1
        private const val BATTERY_CHANNEL_ID = "ring_battery"
        private const val BATTERY_NOTIFICATION_ID = 100
        private const val KIND_LOW_BATTERY = 1
        private const val KIND_CHARGED = 2
        private const val KIND_CASE_LOW = 3

        /** A spare at least this full is worth suggesting as the one to swap to. */
        private const val SWAP_READY_PERCENT = 80

        /** How long to wait for the ring to answer a state request. */
        private const val TELEMETRY_WAIT_MS = 6_000L

        private const val MEASURE_WAIT_MS = 25_000L
        private const val STATE_REPLY_WAIT_MS = 3_000L
        /** Gaps between requests after a ring changes hands: at once, then as a finger warms it. */
        private val SETTLE_REQUESTS_MS = longArrayOf(0, 15_000, 30_000, 45_000, 90_000)
        private const val REDERIVE_MARGIN_MS = 45 * 60_000L

        private const val STALE_BUZZ_MS = 4_000L
        /** Gap between buzzes while the phone is ringing. */
        private const val CALL_ALERT_INTERVAL_MS = 3_000L

        /** A backstop, in case the end of a call is ever missed. */
        private const val MAX_CALL_ALERT_MS = 90_000L
        private const val FIND_BLINKS = 6
        private const val FIND_ON_MS = 500L
        private const val FIND_OFF_MS = 400L

        @Volatile
        var instance: RingService? = null
            private set

        val state = MutableStateFlow(State())
        val observable: StateFlow<State> get() = state

        private fun hasBluetooth(context: Context) = Build.VERSION.SDK_INT < 31 ||
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

        fun applyPolicy(context: Context) {
            SyncWorker.schedule(context)
            val policy = CollectionPolicy(context)
            if (!policy.canConnect() || !hasBluetooth(context) || Settings(context).rings.isEmpty()) {
                instance?.halt()
                context.stopService(Intent(context, RingService::class.java))
                RecoveryNotice.clear(context)
                state.update { it.copy(
                    syncing = false, measuring = null, status = "Disconnected",
                    rings = it.rings.map { ring -> ring.copy(connected = false, phase = LinkPhase.DISCONNECTED,
                        sync = ring.sync.copy(authenticated = false)) },
                ) }
                return
            }
            if (!policy.canCollect()) instance?.protectSleep()
            start(context)
        }

        fun refresh(context: Context, reason: String) {
            if (!CollectionPolicy(context).canCollect() || !hasBluetooth(context)) return
            instance?.refreshStatus(reason) ?: start(context, ACTION_REFRESH)
        }

        private fun launchService(context: Context, intent: Intent) {
            val policy = CollectionPolicy(context)
            if (!policy.canConnect() || !hasBluetooth(context) || Settings(context).rings.isEmpty()) return
            if (intent.action != null && !policy.canCollect()) return
            try {
                context.startForegroundService(intent)
            } catch (_: RuntimeException) {
                RecoveryNotice.show(context)
            }
        }

        fun start(context: Context, action: String? = null) {
            if (action == ACTION_REEXPORT || action == ACTION_EXPORT_HISTORY) {
                val settings = Settings(context)
                if (settings.exportToHealthConnect && settings.epochCalibrated) {
                    HealthExporter(context, RingRepository(RingDatabase.get(context).dao()), settings).retry()
                }
                return
            }
            if (action == ACTION_BUZZ) {
                val service = instance ?: return
                service.scope.launch { service.buzz(null) }
                return
            }
            launchService(context, Intent(context, RingService::class.java).apply { this.action = action })
        }

        fun measure(context: Context, spo2: Boolean) {
            launchService(context, Intent(context, RingService::class.java).apply {
                action = ACTION_MEASURE
                if (spo2) putExtra(EXTRA_MODE, MODE_SPO2)
            })
        }

        fun buzzFor(context: Context, key: String) {
            // Notifications never wake a dead service, queue a stale buzz or start a sync.
            val service = instance ?: return
            if (service.collecting() && hasBluetooth(context)) service.scope.launch { service.buzz(key) }
        }

        fun listenerComponent(context: Context) = android.content.ComponentName(
            context, io.github.ringlink.trigger.RingNotificationListener::class.java,
        )
    }
}
