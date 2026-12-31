package io.github.ringlink.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import io.github.ringlink.protocol.RingTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Each physical link has its own input queue. A session never writes to a replacement link. */
@SuppressLint("MissingPermission")
class RingBleClient(
    private val context: Context,
    private val compatibility: () -> Boolean,
    private val allowed: () -> Boolean,
) {
    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile private var frames = Channel<ByteArray>(256)
    private val operations = Mutex()
    private var ready = CompletableDeferred<Boolean>()
    private var pendingRead: Pair<UUID, CompletableDeferred<ByteArray?>>? = null
    private var pendingWrite: CompletableDeferred<Boolean>? = null
    private var pendingRssi: CompletableDeferred<Int?>? = null
    @Volatile var phase = LinkPhase.DISCONNECTED
        private set
    @Volatile var issue: String? = null
        private set
    @Volatile private var nextTry = 0L
    private var setupDeadline = 0L
    private val setupTimer = Handler(Looper.getMainLooper())
    private var pendingMtu: Runnable? = null
    @Volatile var usingCompatibility = false
        private set
    @Volatile var negotiatedMtu: Int? = null
        private set
    private var failures = 0
    private var backgroundNext = false
    val requests = AtomicInteger()
    val drops = AtomicInteger()
    val retries = AtomicInteger()
    val isConnected get() = phase == LinkPhase.READY
    val connecting get() = gatt != null && !isConnected
    var onChange: ((LinkPhase) -> Unit)? = null
    var onReady: (() -> Unit)? = null

    private fun transition(to: LinkPhase) {
        phase = to
        onChange?.invoke(to)
    }

    /**
     * A history notification may contain several records. Ask for room once, before any
     * discovery or subscription operation. An MTU is a transport limit, never a frame size.
     * Some controllers keep an existing MTU without sending a callback to this client.
     */
    private fun negotiateMtu(g: BluetoothGatt) {
        val fallback = Runnable { discoverAfterMtu(g) }
        pendingMtu = fallback
        val waiting = setupTimer.postDelayed(fallback, MTU_WAIT_MS)
        requests.incrementAndGet()
        if (!waiting || !runCatching { g.requestMtu(REQUESTED_MTU) }.getOrDefault(false)) {
            discoverAfterMtu(g)
        }
    }

    /** Only the first of the callback, refusal and timeout may advance this connection. */
    @Synchronized private fun discoverAfterMtu(g: BluetoothGatt) {
        if (g !== gatt || phase != LinkPhase.DISCOVERING) return
        val timer = pendingMtu ?: return
        pendingMtu = null
        setupTimer.removeCallbacks(timer)
        discover(g)
    }

    private fun discover(g: BluetoothGatt) {
        if (!allowed()) return disconnect()
        requests.incrementAndGet()
        if (!runCatching { g.discoverServices() }.getOrDefault(false)) fail("Discovery refused")
    }

    /** All callbacks check identity while holding the same monitor used by replacement and pause. */
    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            synchronized(this@RingBleClient) {
                if (g !== gatt) return
                if (!allowed()) return disconnect()
                if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                    fail("Bluetooth disconnected ($status)")
                } else if (newState == BluetoothProfile.STATE_CONNECTED &&
                    phase in setOf(LinkPhase.RECONNECTING, LinkPhase.CONNECTING)
                ) {
                    transition(LinkPhase.DISCOVERING)
                    setupDeadline = SystemClock.elapsedRealtime() + 20_000
                    // The upstream setup leaves packet size negotiation to Android.
                    usingCompatibility = compatibility()
                    if (usingCompatibility) discover(g) else negotiateMtu(g)
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            synchronized(this@RingBleClient) {
                if (g !== gatt) return
                if (status == BluetoothGatt.GATT_SUCCESS && mtu > 0) negotiatedMtu = mtu
                discoverAfterMtu(g)
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            synchronized(this@RingBleClient) {
                if (g !== gatt || phase != LinkPhase.DISCOVERING || pendingMtu != null) return
                if (!allowed()) return disconnect()
                transition(LinkPhase.SUBSCRIBING)
                requests.incrementAndGet()
                if (status == BluetoothGatt.GATT_SUCCESS && g.getService(SERVICE) == null) {
                    fail("RingConn service missing. Check the selected device and scan again.")
                } else if (status != BluetoothGatt.GATT_SUCCESS || !runCatching { subscribe(g) }.getOrDefault(false)) {
                    fail("Could not subscribe to ring updates")
                }
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            synchronized(this@RingBleClient) {
                if (d.uuid != CCCD) return
                val next = LinkPolicy.subscribeResult(g, gatt, phase, status == BluetoothGatt.GATT_SUCCESS) ?: return
                if (!allowed()) return disconnect()
                if (next == LinkPhase.BACKOFF) return fail("Subscription failed ($status)")
                failures = 0
                issue = null
                transition(LinkPhase.READY)
                ready.complete(true)
                onReady?.invoke()
            }
        }

        override fun onCharacteristicRead(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            synchronized(this@RingBleClient) {
                if (g === gatt) pendingRead?.takeIf { it.first == ch.uuid }?.second?.complete(
                    value.takeIf { status == BluetoothGatt.GATT_SUCCESS },
                )
            }
        }

        @Deprecated("Pre-33")
        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) =
            onCharacteristicRead(g, ch, ch.value ?: byteArrayOf(), status)

        override fun onCharacteristicWrite(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) {
            synchronized(this@RingBleClient) {
                if (g === gatt && ch.uuid == WRITE_CHAR) pendingWrite?.complete(status == BluetoothGatt.GATT_SUCCESS)
            }
        }

        override fun onReadRemoteRssi(g: BluetoothGatt, rssi: Int, status: Int) {
            synchronized(this@RingBleClient) {
                if (g === gatt) pendingRssi?.complete(rssi.takeIf { status == BluetoothGatt.GATT_SUCCESS && it in -127..20 })
            }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) {
            synchronized(this@RingBleClient) {
                if (g !== gatt || !isConnected || !allowed() || ch.uuid != NOTIFY_CHAR) return
                if (frames.trySend(value.copyOf()).isFailure) {
                    drops.incrementAndGet()
                    fail("Receive queue overflow")
                }
            }
        }

        @Deprecated("Pre-33")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
            ch.value?.let { onCharacteristicChanged(g, ch, it) }
        }
    }

    @Synchronized private fun closeLink() {
        val old = gatt
        gatt = null
        pendingMtu?.let { setupTimer.removeCallbacks(it) }
        pendingMtu = null
        negotiatedMtu = null
        ready.complete(false)
        pendingWrite?.complete(false)
        pendingRead?.second?.complete(null)
        pendingRssi?.complete(null)
        frames.close(IOException(issue ?: "Connection closed"))
        old?.let { runCatching { it.disconnect() }; runCatching { it.close() } }
    }

    @Synchronized fun disconnect() {
        issue = null
        closeLink()
        backgroundNext = false
        failures = 0
        nextTry = 0
        transition(LinkPhase.DISCONNECTED)
    }

    @Synchronized private fun fail(reason: String) {
        issue = reason
        closeLink()
        nextTry = SystemClock.elapsedRealtime() + LinkPolicy.retryMs(++failures)
        backgroundNext = true
        transition(LinkPhase.BACKOFF)
    }

    @Synchronized fun retryNow() {
        if (Handover.retryable(phase)) disconnect()
    }

    @Synchronized fun checkSetup() {
        if (connecting && SystemClock.elapsedRealtime() >= setupDeadline) fail("Bluetooth setup timed out")
    }

    /** Direct once, then a single Android-managed background request. It is never replaced by a refresh. */
    suspend fun connect(address: String): Boolean {
        val wait = synchronized(this) {
            if (!allowed()) return false
            if (isConnected) return true
            checkSetup()
            if (connecting || SystemClock.elapsedRealtime() < nextTry) return false
            val manager = context.getSystemService(BluetoothManager::class.java) ?: return false
            val device = runCatching { manager.adapter?.takeIf { it.isEnabled }?.getRemoteDevice(address) }
                .getOrNull() ?: return false
            val background = backgroundNext
            if (background) retries.incrementAndGet()
            ready = CompletableDeferred()
            frames = Channel(256)
            setupDeadline = SystemClock.elapsedRealtime() + if (background) 600_000 else 30_000
            transition(if (background) LinkPhase.RECONNECTING else LinkPhase.CONNECTING)
            requests.incrementAndGet()
            gatt = runCatching {
                if (allowed()) device.connectGatt(context, background, callback, BluetoothDevice.TRANSPORT_LE) else null
            }.getOrNull()
            if (gatt == null) fail("Connection refused")
            if (background) return false
            ready
        }
        return withTimeoutOrNull(50_000) { wait.await() } ?: synchronized(this) {
            if (ready === wait && connecting) fail("Connection timed out")
            isConnected
        }
    }

    @Synchronized fun stream(reset: Boolean = true): RingTransport {
        val link = gatt ?: throw IOException("Disconnected")
        if (!allowed() || !isConnected) throw IOException("Ring unavailable")
        val queue = frames
        while (reset && queue.tryReceive().isSuccess) { /* discard old session responses */ }
        return object : RingTransport {
            override val incoming = queue
            override suspend fun write(bytes: ByteArray) {
                if (!send(link, bytes)) throw IOException("Bluetooth write refused or paused")
            }
        }
    }

    fun current(stream: RingTransport) = stream.incoming === frames && isConnected && allowed()

    suspend fun writeOnce(bytes: ByteArray, permitted: () -> Boolean = { true }): Boolean {
        val link = gatt ?: return false
        return send(link, bytes, permitted)
    }

    @Suppress("DEPRECATION")
    private suspend fun send(link: BluetoothGatt, bytes: ByteArray, permitted: () -> Boolean = { true }): Boolean = operations.withLock {
        val done = CompletableDeferred<Boolean>()
        val started = synchronized(this) {
            if (!LinkPolicy.mayWrite(link, gatt, phase, allowed) || !permitted()) return@withLock false
            val ch = link.getService(SERVICE)?.getCharacteristic(WRITE_CHAR) ?: return@withLock false
            pendingWrite = done
            requests.incrementAndGet()
            runCatching {
                if (Build.VERSION.SDK_INT >= 33) {
                    link.writeCharacteristic(ch, bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == android.bluetooth.BluetoothStatusCodes.SUCCESS
                } else {
                    ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    ch.value = bytes
                    link.writeCharacteristic(ch)
                }
            }.getOrDefault(false)
        }
        try {
            started && withTimeoutOrNull(WRITE_TIMEOUT_MS) { done.await() } == true
        } finally {
            synchronized(this) {
                pendingWrite = null
                if (started && !done.isCompleted && gatt === link) fail("Write timed out")
            }
        }
    }

    suspend fun writeReliably(bytes: ByteArray, attempts: Int = 3): Boolean {
        val link = gatt ?: return false
        repeat(attempts) { attempt ->
            if (!allowed() || link !== gatt) return false
            if (send(link, bytes)) return true
            delay(RETRY_BASE_MS + attempt * RETRY_STEP_MS)
        }
        return false
    }

    suspend fun readRssi(): Int? = operations.withLock {
        val link = gatt ?: return@withLock null
        val done = CompletableDeferred<Int?>()
        synchronized(this) {
            if (link !== gatt || !isConnected || !allowed()) return@withLock null
            pendingRssi = done
            requests.incrementAndGet()
            if (!runCatching { link.readRemoteRssi() }.getOrDefault(false)) done.complete(null)
        }
        try {
            withTimeoutOrNull(RSSI_TIMEOUT_MS) { done.await() }
        } finally {
            synchronized(this) { pendingRssi = null }
        }
    }

    suspend fun readDeviceInfo(): DeviceInfo? {
        val link = gatt ?: return null
        val service = link.getService(DIS_SERVICE) ?: return null
        suspend fun read(uuid: UUID): String? = operations.withLock {
            val ch = service.getCharacteristic(uuid) ?: return@withLock null
            val slot = CompletableDeferred<ByteArray?>()
            synchronized(this) {
                if (link !== gatt || !isConnected || !allowed()) return@withLock null
                pendingRead = uuid to slot
                requests.incrementAndGet()
                if (!runCatching { link.readCharacteristic(ch) }.getOrDefault(false)) slot.complete(null)
            }
            try {
                withTimeoutOrNull(READ_TIMEOUT_MS) { slot.await() }?.toString(Charsets.UTF_8)?.trim()?.ifEmpty { null }
            } finally {
                synchronized(this) {
                    pendingRead = null
                    if (!slot.isCompleted && link === gatt) fail("Device information read interrupted")
                }
            }
        }
        return DeviceInfo(read(DIS_MANUFACTURER), read(DIS_MODEL), null, read(DIS_FIRMWARE), read(DIS_HARDWARE))
            .takeUnless { it.isEmpty }
    }

    private fun subscribe(g: BluetoothGatt): Boolean {
        val service = g.getService(SERVICE) ?: return false
        val notify = service.getCharacteristic(NOTIFY_CHAR) ?: return false
        if (!g.setCharacteristicNotification(notify, true)) return false
        val cccd = notify.getDescriptor(CCCD) ?: return false
        return if (Build.VERSION.SDK_INT >= 33) {
            g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) ==
                android.bluetooth.BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            run {
                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                g.writeDescriptor(cccd)
            }
        }
    }

    companion object {
        val SERVICE: UUID = UUID.fromString("8327ad99-2d87-4a22-a8ce-6dd7971c0437")
        val WRITE_CHAR: UUID = UUID.fromString("8327ad98-2d87-4a22-a8ce-6dd7971c0437")
        val NOTIFY_CHAR: UUID = UUID.fromString("8327ad97-2d87-4a22-a8ce-6dd7971c0437")
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private const val REQUESTED_MTU = 517
        private const val MTU_WAIT_MS = 2_500L
        private const val WRITE_TIMEOUT_MS = 5_000L
        private const val READ_TIMEOUT_MS = 3_000L
        private const val RSSI_TIMEOUT_MS = 500L

        private val DIS_SERVICE: UUID = UUID.fromString("0000180a-0000-1000-8000-00805f9b34fb")
        private val DIS_MODEL: UUID = UUID.fromString("00002a24-0000-1000-8000-00805f9b34fb")
        private val DIS_FIRMWARE: UUID = UUID.fromString("00002a26-0000-1000-8000-00805f9b34fb")
        private val DIS_HARDWARE: UUID = UUID.fromString("00002a27-0000-1000-8000-00805f9b34fb")
        private val DIS_MANUFACTURER: UUID = UUID.fromString("00002a29-0000-1000-8000-00805f9b34fb")
        private const val RETRY_BASE_MS = 120L
        private const val RETRY_STEP_MS = 60L

        /** Ring advertising names look like "RingConn Gen3-F749". */
        fun looksLikeRing(name: String?): Boolean =
            Handover.named(name)
    }
}
