package io.github.ringlink.bridge

internal object AccessWindow {
    fun matchesRing(approved: String?, current: String?): Boolean =
        !approved.isNullOrBlank() && approved == current

    fun permits(client: String, approved: String?, scope: String, grants: Set<String>,
        now: Long, expires: Long): Boolean =
        client.isNotBlank() && client == approved && scope in grants &&
            now > 0 && expires > now && expires-now <= 86_400_000L

    fun alert(now: Long, expiry: Long, seenUntil: Long, last: Long): String? = when {
        now <= 0L || expiry <= now || expiry-now > 15_000L -> "expired"
        seenUntil > now -> "duplicate"
        last > 0 && now-last < 5_000L -> "suppressed"
        else -> null
    }
}
