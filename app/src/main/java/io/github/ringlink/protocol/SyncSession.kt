package io.github.ringlink.protocol

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull

/** Moves bytes to and from the ring. Implemented over BLE in production, faked in tests. */
interface RingTransport {
    suspend fun write(bytes: ByteArray)
    /** Frames arriving from the notify characteristic. */
    val incoming: Channel<ByteArray>
}

/**
 * Where drained records go.
 *
 * CONTRACT: these methods MUST persist durably before returning. Acknowledging a page advances the
 * ring's single shared resume pointer, and the ring then discards that data — so anything acked but
 * not stored is gone permanently. Testers lost whole nights of history to exactly this.
 */
interface RecordSink {
    suspend fun commitPage(page: HistoryPage): PageReceipt
    suspend fun onDescriptor(descriptor: Descriptor)
}

enum class SessionFailure(val detail: String) {
    NO_REPLY("A1a · No ring notifications in 10 seconds"),
    OTHER_TRAFFIC("A1b · Notifications received but no initial status in 10 seconds"),
    SHORT_REPLY("A2 · Incomplete initial status reply"),
    NO_CONFIRMATION("A3 · No session confirmation within 10 seconds"),
}

data class SyncStats(
    val epochs: Int = 0,
    val sportIntervals: Int = 0,
    val pages: Int = 0,
    val newestCounter: Long = 0,
    val channelsDrained: Int = 0,
    val replayedPages: Int = 0,
    val quarantinedPages: Int = 0,
    val failure: String? = null,
    val complete: Boolean = false,
) {
    fun failed(reason: String) = copy(failure = reason, complete = false)
}

/**
 * Drives one history sync: authenticate, then drain each channel, acknowledging pages so the ring
 * keeps streaming.
 *
 * Deliberately conservative about when it runs: the ACK is a destructive read, and syncing during
 * the night shreds the backlog the ring is still accumulating.
 */
class SyncSession(
    private val macAddress: String,
    private val transport: RingTransport,
    private val sink: RecordSink,
    private val clock: RingClock,
    private val now: () -> Long = { System.currentTimeMillis() / 1000 },
    private val firmware: String? = null,
) {

    /** Null means the session opened. Silence alone cannot establish rejection. */
    suspend fun openSession(): SessionFailure? {
        transport.write(Opcodes.STATUS_HELLO)
        var sawTraffic = false
        val challengeFrame = awaitFrame(Opcodes.RESP_STATUS, AUTH_TIMEOUT_MS) { sawTraffic = true }
            ?: return if (sawTraffic) SessionFailure.OTHER_TRAFFIC else SessionFailure.NO_REPLY
        if (challengeFrame.size < 3) return SessionFailure.SHORT_REPLY
        transport.write(RingAuth.replyTo(challengeFrame, macAddress))
        awaitFrame(Opcodes.RESP_STATUS, AUTH_TIMEOUT_MS) ?: return SessionFailure.NO_CONFIRMATION
        return null
    }

    suspend fun syncHistory(channels: IntArray = Opcodes.HISTORY_CHANNELS): SyncStats {
        if (channels.isEmpty()) return SyncStats(failure = "No channels requested")
        val drain = Drain()
        for (channel in channels) {
            val failure = try {
                val done = withTimeoutOrNull(CHANNEL_BUDGET_MS) { drain.channel(channel) }
                when {
                    done == null -> "Channel timed out"
                    done.isEmpty() -> null
                    else -> done
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Do not expose raw packet contents, addresses or database errors in status text.
                "Ring disconnected or Bluetooth write failed"
            }
            if (failure != null) return drain.stats.failed(failure)
            drain.stats = drain.stats.copy(channelsDrained = drain.stats.channelsDrained + 1)
        }
        if (drain.stats.quarantinedPages > 0) return drain.stats.failed("History pages quarantined")
        // Only complete vital pages can substantiate an anchor. Sport and optical clocks are separate.
        if (drain.newestVital > 0) clock.calibrate(drain.newestVital, drain.newestReceivedAt)
        return drain.stats.copy(complete = true)
    }

    /** Keep counts of durable rows even when the next write, including the ACK, fails. */
    private inner class Drain {
        var stats = SyncStats()
        var newestVital = 0L
        var newestReceivedAt = 0L

        /** Empty reason denotes an explicit end or a confirmed empty channel. */
        suspend fun channel(channel: Int): String {
            transport.write(Opcodes.syncOpen(clock.cursorForNow(now()), channel))
            val open = awaitFrame(Opcodes.RESP_SYNC_OPEN, OPEN_TIMEOUT_MS) ?: return "Missing channel reply"
            if (open.size < 4 || !Frame.isValid(open)) return "Invalid channel reply"
            when (open[1].toInt() and 0xff) {
                0xff -> return ""
                0 -> Unit
                else -> return "Channel refused"
            }
            transport.write(Opcodes.FETCH)
            var lastDescriptor: ByteArray? = null
            var started = false
            while (true) {
                val wait = if (started) AFTER_PAGE_MS else BEFORE_PAGE_MS
                val frame = withTimeoutOrNull(wait) { transport.incoming.receive() }
                    ?: return "Missing end of history"
                if (frame.isEmpty()) return "Empty Bluetooth frame"
                val opcode = frame[0].toInt() and 0xff
                if (opcode == Opcodes.RESP_PAGE_4C || opcode == Opcodes.RESP_PAGE_4D ||
                    opcode == Opcodes.RESP_PAGE_47
                ) {
                    val page = HistoryPage.decode(frame, channel, now() * 1000, firmware, clock)
                    val receipt = try {
                        sink.commitPage(page)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        return "Could not save history. Check available storage"
                    }
                    stats = stats.copy(
                        pages = stats.pages + 1,
                        replayedPages = stats.replayedPages + if (receipt.replay) 1 else 0,
                        quarantinedPages = stats.quarantinedPages + if (page.quarantine != null) 1 else 0,
                        epochs = stats.epochs + receipt.epochs,
                        sportIntervals = stats.sportIntervals + receipt.sport,
                        newestCounter = maxOf(stats.newestCounter, page.newestCounter),
                    )
                    if (page.newestVital > newestVital) {
                        newestVital = page.newestVital
                        newestReceivedAt = page.receivedAt / 1000
                    }
                    // Never acknowledge a corrupted transmission. A structurally unknown but
                    // checksummed page can be handed off only after its full bytes are recoverable.
                    if (!Frame.isValid(frame)) return "Damaged history page"
                    transport.write(checkNotNull(Opcodes.ackFor(opcode)))
                    started = true
                    continue
                }
                if (!Frame.isValid(frame)) return "Invalid Bluetooth reply"
                when (opcode) {
                    Opcodes.RESP_HEARTBEAT -> transport.write(Opcodes.HEARTBEAT_ACK)
                    Opcodes.RESP_DESCRIPTOR_FETCH, Opcodes.RESP_DESCRIPTOR_QUERY -> {
                        Descriptor.parse(frame)?.let { sink.onDescriptor(it) }
                        if (lastDescriptor == null || !frame.contentEquals(lastDescriptor)) {
                            lastDescriptor = frame.copyOf()
                            transport.write(Opcodes.FETCH)
                        }
                    }
                    // A single 0x50 byte also passes the generic checksum exemption.
                    Opcodes.RESP_END_OF_HISTORY -> return if (frame.size >= 9) "" else "Short end of history"
                }
            }
        }
    }

    /** Wait for a specific response id, discarding unrelated frames that arrive first. */
    private suspend fun awaitFrame(responseId: Int, timeoutMs: Long, onOther: () -> Unit = {}): ByteArray? =
        withTimeoutOrNull(timeoutMs) {
            var result: ByteArray? = null
            while (result == null) {
                val f = transport.incoming.receive()
                if (f.isNotEmpty() && (f[0].toInt() and 0xff) == responseId) result = f else onOther()
            }
            result
        }

    private companion object {
        const val AUTH_TIMEOUT_MS = 10_000L
        const val OPEN_TIMEOUT_MS = 4_000L
        const val BEFORE_PAGE_MS = 12_000L
        const val AFTER_PAGE_MS = 3_000L
        const val CHANNEL_BUDGET_MS = 180_000L
    }
}
