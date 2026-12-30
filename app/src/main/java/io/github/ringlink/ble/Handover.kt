package io.github.ringlink.ble

internal object Handover {
    fun named(value: String?) = value?.trim()?.let {
        it.startsWith("RingConn", true) || it.startsWith("Ring Conn", true) ||
            it.startsWith("Ring ", true) || it.startsWith("RingConn-", true)
    } == true

    fun advertised(cached: String?, broadcast: String?, hasService: Boolean): String? =
        listOf(broadcast, cached).firstOrNull(::named)?.trim() ?: if (hasService) "RingConn" else null

    fun retryable(phase: LinkPhase) = phase == LinkPhase.RECONNECTING || phase == LinkPhase.BACKOFF

    fun label(phase: LinkPhase) = when (phase) {
        LinkPhase.CONNECTING -> "Connecting to the ring…"
        LinkPhase.RECONNECTING -> "Waiting for the ring to come into range"
        LinkPhase.DISCOVERING -> "Checking ring services…"
        LinkPhase.SUBSCRIBING -> "Enabling ring updates…"
        LinkPhase.BACKOFF -> "Connection failed"
        LinkPhase.READY -> "Connected to RingLink"
        LinkPhase.SYNCING -> "Saving history"
        LinkPhase.DISCONNECTED -> "Not connected"
    }
}
