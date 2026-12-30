package io.github.ringlink.protocol

/** One immutable-by-ownership snapshot. A partial decode must never be mistaken for a full page. */
class HistoryPage private constructor(
    val bytes: ByteArray,
    val channel: Int,
    val receivedAt: Long,
    val firmware: String?,
    val anchor: Long,
    val evidence: String,
    val quarantine: String?,
    val epochs: List<EpochRecord>,
    val sport: List<SportRecord>,
    val firstCounter: Long?,
) {
    val opcode: Int get() = bytes[0].toInt() and 0xff
    val newestVital: Long get() = epochs.maxOfOrNull { it.counter } ?: 0
    val newestCounter: Long get() = maxOf(newestVital, sport.maxOfOrNull { it.counter } ?: 0)

    companion object {
        const val DECODER_VERSION = 2

        fun decode(
            frame: ByteArray,
            channel: Int,
            receivedAt: Long,
            firmware: String?,
            clock: RingClock,
        ): HistoryPage {
            val bytes = frame.copyOf()
            val opcode = bytes[0].toInt() and 0xff
            val width = when (opcode) {
                Opcodes.RESP_PAGE_4C -> EpochRecord.LENGTH
                Opcodes.RESP_PAGE_4D -> SportRecord.LENGTH
                Opcodes.RESP_PAGE_47 -> 47
                else -> error("Unsupported page opcode")
            }
            val body = bytes.size - 4 // three header bytes and one checksum
            val first = if (body >= 4) Frame.u32(bytes, 3) else null
            var problem = when {
                !Frame.isValid(bytes) -> "Bad checksum"
                body <= 0 -> "Empty page"
                body % width != 0 -> "Unrecognised record size"
                else -> null
            }
            val vitals = if (problem == null && opcode == Opcodes.RESP_PAGE_4C) Pages.epochs(bytes) else emptyList()
            val sport = if (problem == null && opcode == Opcodes.RESP_PAGE_4D) Pages.sport(bytes) else emptyList()
            val counters = when (opcode) {
                Opcodes.RESP_PAGE_4C -> vitals.map { it.counter }
                Opcodes.RESP_PAGE_4D -> sport.map { it.counter }
                else -> if (problem == null) Pages.perfusionCounters(bytes) else emptyList()
            }
            if (problem == null && (counters.isEmpty() || counters.size != body / width)) {
                problem = "Incomplete decode"
            }
            val evidence = when {
                opcode == Opcodes.RESP_PAGE_47 -> RingClock.EXCLUDED
                counters.any { it == 0L } -> RingClock.INVALID
                else -> clock.evidence(counters.maxOrNull() ?: 0, receivedAt / 1000)
            }
            if (problem == null && evidence in setOf(RingClock.INVALID, RingClock.FUTURE, RingClock.UNKNOWN)) {
                problem = evidence
            }
            return HistoryPage(
                bytes, channel, receivedAt, firmware, clock.epoch(),
                if (opcode == Opcodes.RESP_PAGE_4D && problem == null) RingClock.EXCLUDED else evidence,
                problem, if (problem == null) vitals else emptyList(),
                if (problem == null) sport else emptyList(), first,
            )
        }
    }
}

/** Counts only new rows. A duplicate frame may still merge absent fields into old rows. */
data class PageReceipt(val replay: Boolean, val epochs: Int, val sport: Int)
