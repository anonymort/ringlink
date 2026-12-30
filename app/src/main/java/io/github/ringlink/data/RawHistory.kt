package io.github.ringlink.data

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import io.github.ringlink.protocol.HistoryPage
import io.github.ringlink.protocol.RingClock
import java.security.MessageDigest
import java.util.Base64

/**
 * One row per original wire page per ring and channel, including the header and checksum.
 * The five motion bytes for epoch i occupy [5*i, 5*i+5) in motion30s, in wire order.
 * Existing v6 summaries cannot be expanded back into their original bytes.
 */
@Entity(tableName = "raw_history", indices = [Index("ringId", "evidence", "recordAnchor")])
data class RawHistory(
    @PrimaryKey val id: String,
    val ringId: String,
    val channel: Int,
    val opcode: Int,
    val firstCounter: Long?,
    val receivedAt: Long,
    val firmware: String?,
    val decoder: Int,
    val recordAnchor: Long,
    val cursorAnchor: Long,
    val evidence: String,
    val quarantine: String?,
    val payload: ByteArray,
    val motion30s: ByteArray,
) {
    companion object {
        /** A retry can occur hours later. Receive time is therefore not part of the key. */
        fun key(ringId: String, channel: Int, bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update(ringId.toByteArray(Charsets.UTF_8))
            digest.update(channel.toByte())
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest.digest(bytes))
        }

        fun from(ringId: String, page: HistoryPage) = RawHistory(
            id = key(ringId, page.channel, page.bytes),
            ringId = ringId,
            channel = page.channel,
            opcode = page.opcode,
            firstCounter = page.firstCounter,
            receivedAt = page.receivedAt,
            firmware = page.firmware,
            decoder = HistoryPage.DECODER_VERSION,
            recordAnchor = page.anchor,
            cursorAnchor = RingClock.CURSOR_EPOCH,
            evidence = page.evidence,
            quarantine = page.quarantine,
            payload = page.bytes,
            motion30s = ByteArray(page.epochs.size * 5) { page.epochs[it / 5].motion[it % 5].toByte() },
        )
    }
}
