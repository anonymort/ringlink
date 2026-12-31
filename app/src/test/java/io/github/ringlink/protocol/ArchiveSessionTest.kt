package io.github.ringlink.protocol

import io.github.ringlink.data.RawHistory
import io.github.ringlink.backup.BackupFormat
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import io.github.ringlink.ble.RingOutcome
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class ArchiveSessionTest {
    private val now = 1_787_949_253L
    private val counter = now - RingClock.DEFAULT_EPOCH - 221
    private val oneChannel = intArrayOf(Opcodes.CHANNEL_SLEEP)
    private val open = byteArrayOf(0x82.toByte(), 0, 0, 0x82.toByte())
    private val empty = byteArrayOf(0x82.toByte(), -1, 0, 0x7d)
    private val end = byteArrayOf(0x50, 0, 0, 0x15, 0x12, 0x0c, 0x22, 0xaa.toByte(), 0xe4.toByte())

    private fun frame(code: Int, width: Int, stamp: Long = counter): ByteArray {
        val page = ByteArray(width + 4)
        page[0] = code.toByte()
        if (width >= 4) repeat(4) { page[3 + it] = (stamp shr (24 - 8 * it)).toByte() }
        if (width == 23) repeat(5) { page[13 + it] = (it + 1).toByte() }
        page[page.lastIndex] = Frame.xorTrailer(page, page.lastIndex)
        return page
    }

    private class Journal : RecordSink {
        val pages = mutableMapOf<String, RawHistory>()
        val vitals = mutableSetOf<Long>()
        val sport = mutableSetOf<Long>()
        var full = false

        override suspend fun onDescriptor(descriptor: Descriptor) = Unit
        override suspend fun commitPage(page: HistoryPage): PageReceipt {
            if (full) throw IOException("No space")
            val row = RawHistory.from("test", page)
            val replay = pages.putIfAbsent(row.id, row) != null
            return PageReceipt(replay, page.epochs.count { vitals.add(it.counter) }, page.sport.count { sport.add(it.counter) })
        }
    }

    private class Link(val journal: Journal, vararg replies: ByteArray) : RingTransport {
        var failAck = false
        val acks = mutableListOf<Int>()
        override val incoming = Channel<ByteArray>(Channel.UNLIMITED)
        init { replies.forEach { incoming.trySend(it).getOrThrow() } }

        override suspend fun write(bytes: ByteArray) {
            val opcode = bytes[0].toInt() and 0xff
            if (opcode in listOf(0xcc, 0xcd, 0xc7)) {
                assertTrue("ACK before durable commit", journal.pages.values.any { it.opcode == opcode - 128 })
                acks += opcode
                if (failAck) throw IOException("refused")
            }
        }
    }

    private fun session(link: Link, clock: RingClock = RingClock()) =
        SyncSession("test", link, link.journal, clock, { now }, "FR05-test")

    private fun attempt(link: Link) =
        SyncSession("00:00:00:00:00:00", link, link.journal, RingClock())

    @Test fun silentRingDoesNotSuggestBluetoothPermissions() = runTest {
        val link = Link(Journal())
        val failure = attempt(link).openSession()
        assertEquals(SessionFailure.NO_REPLY, failure)
        val outcome = RingOutcome(failure = failure?.detail, failures = 3)
        assertTrue(outcome.sessionFailed)
        assertTrue(outcome.useCompatibility)
        assertFalse(outcome.summary().contains("Nearby"))
        assertTrue(link.acks.isEmpty())
    }

    @Test fun unexpectedTrafficDiffersFromNoNotifications() = runTest {
        val link = Link(Journal(), empty, end)
        val failure = attempt(link).openSession()
        assertEquals(SessionFailure.OTHER_TRAFFIC, failure)
        assertTrue(RingOutcome(failure = failure?.detail).useCompatibility)
        assertTrue(link.acks.isEmpty())
        assertTrue(link.journal.pages.isEmpty())
    }

    @Test fun unrelatedNotificationBeforeValidStatusDoesNotBlockSession() = runTest {
        val status = byteArrayOf(Opcodes.RESP_STATUS.toByte(), 0, 1, 0)
        val link = Link(Journal(), empty, status, end, status)
        assertNull(attempt(link).openSession())
        assertTrue(link.acks.isEmpty())
    }

    @Test fun shortStatusStopsSession() = runTest {
        val link = Link(Journal(), byteArrayOf(Opcodes.RESP_STATUS.toByte()))
        assertEquals(SessionFailure.SHORT_REPLY, attempt(link).openSession())
        assertTrue(link.acks.isEmpty())
    }

    @Test fun missingConfirmationDiffersFromSilentRing() = runTest {
        val link = Link(Journal(), byteArrayOf(Opcodes.RESP_STATUS.toByte(), 0, 1, 0))
        assertEquals(SessionFailure.NO_CONFIRMATION, attempt(link).openSession())
        assertTrue(link.acks.isEmpty())
    }

    @Test fun delayedNotificationsCanCompleteSession() = runTest {
        val link = Link(Journal())
        launch {
            repeat(2) {
                delay(5_000)
                link.incoming.send(byteArrayOf(Opcodes.RESP_STATUS.toByte(), 0, 1, 0))
            }
        }
        assertNull(attempt(link).openSession())
        assertTrue(link.acks.isEmpty())
    }

    @Test fun parentTimeoutIsNotReportedAsSessionFailure() = runTest {
        assertNull(withTimeoutOrNull(500) { attempt(Link(Journal())).openSession() })
    }

    @Test fun allPagesCommitBeforeAckAndRoundTrip() = runTest {
        val epoch = frame(0x4c, 23)
        val optical = frame(0x47, 47, counter + 14_400)
        val sport = frame(0x4d, 11)
        val link = Link(Journal(), open, epoch, optical, end, empty, open, sport, end)
        val clock = RingClock()
        val report = session(link, clock).syncHistory()
        assertTrue(report.complete)
        assertTrue(clock.isCalibrated())
        assertEquals(3, report.channelsDrained)
        assertEquals(listOf(0xcc, 0xc7, 0xcd), link.acks)
        assertEquals(1, report.epochs)
        assertEquals(1, report.sportIntervals)
        assertEquals(counter, report.newestCounter)
        val pages = link.journal.pages.values.toList()
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5), pages.first().motion30s)
        assertArrayEquals(optical, pages[1].payload)
        for (raw in pages) {
            val restored = BackupFormat.decodeRaw(BackupFormat.encode(raw))
            assertArrayEquals(raw.payload, restored.payload)
            assertArrayEquals(raw.motion30s, restored.motion30s)
            assertEquals(raw.id, restored.id)
            assertEquals("FR05-test", restored.firmware)
            assertEquals(now * 1000, restored.receivedAt)
            assertEquals(raw.firstCounter, restored.firstCounter)
        }
    }

    @Test fun interruptedAckCanReplayAfterRestartWithoutDuplicateSamples() = runTest {
        val journal = Journal()
        val epoch = frame(0x4c, 23)
        val link = Link(journal, open, epoch, end).apply { failAck = true }
        val first = session(link).syncHistory(oneChannel)
        assertFalse(first.complete)
        assertEquals(1, first.epochs)
        val next = session(Link(journal, open, epoch, epoch, end, open, epoch, end, empty)).syncHistory()
        assertTrue(next.complete)
        assertEquals(0, next.epochs)
        assertEquals(2, next.replayedPages)
        assertEquals(2, journal.pages.size) // separate wire pages in two channels
        assertEquals(1, journal.vitals.size)
    }

    @Test fun commitFailureAndDamagedFramesAreNeverAcknowledged() = runTest {
        val frame = frame(0x4c, 23)
        val diskFull = Link(Journal().apply { full = true }, open, frame, end)
        assertFalse(session(diskFull).syncHistory(oneChannel).complete)
        assertTrue(diskFull.acks.isEmpty())
        frame[3] = 42
        val invalid = Link(Journal(), open, frame, end)
        assertFalse(session(invalid).syncHistory(oneChannel).complete)
        assertTrue(invalid.acks.isEmpty())
        assertArrayEquals(frame, invalid.journal.pages.values.single().payload)
    }

    @Test fun unsupportedEmptyAndFuturePagesAreRecoverableButIncomplete() = runTest {
        val link = Link(Journal(), open, frame(0x4c, 24), frame(0x4d, 0), frame(0x4c, 23, counter + 14_400), end)
        val clock = RingClock()
        val result = session(link, clock).syncHistory(oneChannel)
        assertFalse(result.complete)
        assertFalse(clock.isCalibrated())
        assertEquals(3, result.quarantinedPages)
        assertTrue(link.journal.pages.values.all { it.quarantine != null })
        assertEquals(0, result.epochs)
    }

    @Test fun opticalAndSportNeverCalibrateClock() = runTest {
        val link = Link(Journal(), open, frame(0x47, 47), frame(0x4d, 11), end)
        val clock = RingClock()
        assertTrue(session(link, clock).syncHistory(oneChannel).complete)
        assertFalse(clock.isCalibrated())
    }

    /** Synthetic fixtures only. A firmware label is never evidence for choosing a time origin. */
    @Test fun firmwareLabelsCrossedWithBothAnchorsAndUnrecognisedLayouts() = runTest {
        for (firmware in listOf("FR05.005", "FR05.010", "FR05.012", "unknown", null)) {
            for (origin in listOf(RingClock.DEFAULT_EPOCH, RingClock.ALTERNATE_EPOCH)) {
                val clock = RingClock(origin)
                val vital = frame(0x4c, 23, now - origin - 150)
                val link = Link(Journal(), open, vital, end, empty, empty)
                val result = SyncSession("test", link, link.journal, clock, { now }, firmware).syncHistory()
                assertTrue(result.complete)
                assertTrue(clock.isCalibrated())
                val raw = link.journal.pages.values.single()
                assertEquals(firmware, raw.firmware)
                assertEquals(origin, raw.recordAnchor)
                assertEquals(RingClock.CURSOR_EPOCH, raw.cursorAnchor)
                assertEquals(RingClock.CORROBORATED, raw.evidence)
                for (code in listOf(0x4c, 0x4d, 0x47)) {
                    val unknown = frame(code, 53)
                    val page = HistoryPage.decode(unknown, 0, now * 1000, firmware, clock)
                    assertNotNull(page.quarantine)
                    assertTrue(page.epochs.isEmpty() && page.sport.isEmpty())
                    assertArrayEquals(unknown, page.bytes)
                }
            }
        }
    }

    @Test fun corruptOpeningAndClosedQueueDoNotConfirmAChannel() = runTest {
        val corrupt = empty.copyOf().apply { this[2] = 1 }
        val bad = session(Link(Journal(), corrupt)).syncHistory(oneChannel)
        assertFalse(bad.complete)
        assertEquals(0, bad.channelsDrained)
        val overflow = Link(Journal(), open, frame(0x4c, 23))
        overflow.incoming.close(IOException("queue overflow"))
        val report = session(overflow).syncHistory(oneChannel)
        assertFalse(report.complete)
        assertEquals(1, report.epochs)
    }

    @Test fun missingOrTruncatedFramesAndDisconnectAreNotSuccess() = runTest {
        assertTrue(session(Link(Journal(), empty, empty, empty)).syncHistory().complete)
        assertFalse(session(Link(Journal(), empty, empty)).syncHistory().complete)
        assertFalse(session(Link(Journal(), open, byteArrayOf(0x50))).syncHistory(oneChannel).complete)
        val partial = session(Link(Journal(), open, frame(0x4c, 23))).syncHistory(oneChannel)
        assertEquals(1, partial.epochs)
        assertFalse(partial.complete)
        assertFalse(session(Link(Journal(), open).also { it.incoming.close() }).syncHistory(oneChannel).complete)
    }
}
