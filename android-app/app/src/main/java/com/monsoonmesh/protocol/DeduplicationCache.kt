package com.monsoonmesh.protocol

/**
 * Thread-safe bounded LRU + TTL cache for packet deduplication and Gateway ACK tombstones.
 */
class DeduplicationCache(
    private val maxEntries: Int = 2048,
    private val ttlMs: Long = 12L * 60L * 60L * 1000L
) {
    private val seenAt = object : LinkedHashMap<Long, Long>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Long>?): Boolean =
            size > maxEntries
    }

    private val ackedAt = object : LinkedHashMap<Long, Long>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Long>?): Boolean =
            size > maxEntries
    }

    @Synchronized
    fun hasSeen(messageId: Long, nowMs: Long = System.currentTimeMillis()): Boolean {
        val ts = seenAt[messageId] ?: return false
        if (nowMs - ts > ttlMs) {
            seenAt.remove(messageId)
            return false
        }
        return true
    }

    @Synchronized
    fun markSeen(messageId: Long, nowMs: Long = System.currentTimeMillis()) {
        seenAt[messageId] = nowMs
    }

    @Synchronized
    fun isAcked(messageId: Long, nowMs: Long = System.currentTimeMillis()): Boolean {
        val ts = ackedAt[messageId] ?: return false
        if (nowMs - ts > ttlMs) {
            ackedAt.remove(messageId)
            return false
        }
        return true
    }

    @Synchronized
    fun markAcked(messageId: Long, nowMs: Long = System.currentTimeMillis()) {
        ackedAt[messageId] = nowMs
        seenAt[messageId] = nowMs
    }

    @Synchronized
    fun seenCount(): Int = seenAt.size

    @Synchronized
    fun ackedCount(): Int = ackedAt.size
}
