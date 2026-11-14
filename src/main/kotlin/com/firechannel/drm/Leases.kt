package com.firechannel.drm

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * Concurrent-stream limits via short leases (docs/architecture.md §3.2). A license or renewal holds a slot until expiry.
 * In memory: correct for one instance only. Moving to a shared store (Redis) is required before running >1 replica.
 */
class Leases(private val maxPerAccount: Int, private val duration: Duration, private val clock: Clock) {
    private val accounts = ConcurrentHashMap<String, MutableMap<String, Instant>>()

    private fun active(account: String): MutableMap<String, Instant> {
        val m = accounts.computeIfAbsent(account) { HashMap() }
        val now = clock.instant()
        m.entries.removeIf { !it.value.isAfter(now) }
        return m
    }

    /** Takes or refreshes a slot. False when the account is already at its limit with other sessions. */
    fun acquire(account: String, sessionId: String): Boolean {
        val m = active(account)
        synchronized(m) {
            if (sessionId !in m && m.size >= maxPerAccount) return false
            m[sessionId] = clock.instant().plus(duration)
            return true
        }
    }

    /** Removes expired leases and accounts with none left. Scheduled every minute; without it, one-off accounts leak. */
    fun sweep() {
        val now = clock.instant()
        accounts.entries.removeIf { (_, m) -> synchronized(m) { m.entries.removeIf { !it.value.isAfter(now) }; m.isEmpty() } }
    }

    /** Accounts holding at least one live lease (gauge for observability). */
    fun activeAccounts(): Int = accounts.size

    val durationSec: Long get() = duration.seconds

    /** Ends a live session and frees its slot. False if the session is unknown or already expired. */
    fun release(account: String, sessionId: String): Boolean {
        val m = active(account)
        synchronized(m) { return m.remove(sessionId) != null }
    }

    /** Extends a live session. Null if the session is unknown or already expired. */
    fun renew(account: String, sessionId: String): Instant? {
        val m = active(account)
        synchronized(m) {
            if (sessionId !in m) return null
            return clock.instant().plus(duration).also { m[sessionId] = it }
        }
    }
}
