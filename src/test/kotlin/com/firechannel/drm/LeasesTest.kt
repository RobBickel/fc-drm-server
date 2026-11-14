package com.firechannel.drm

import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals

class LeasesTest {
    @Test fun `sweep drops expired leases and empty accounts so memory stays bounded`() {
        val clock = FakeClock(); val leases = Leases(2, Duration.ofMinutes(10), clock)
        repeat(1_000) { leases.acquire("acct-$it", "s") }
        clock.advance(Duration.ofMinutes(5))
        leases.acquire("still-watching", "s")
        clock.advance(Duration.ofMinutes(6)) // first 1,000 expired; "still-watching" has 4 min left
        leases.sweep()
        assertEquals(1, leases.activeAccounts())
    }
}
