package com.jetbrains.kmpapp.downloads

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class BandwidthTest {
    @Test fun sharedBudgetAndHotChange() {
        var now = 0L
        var rate = 256
        val budget = Bandwidth({ rate }, { now }, { now += it })
        repeat(8) { budget.pace(32 * 1024) {} }
        assertEquals(1_000_000_000L, now)
        rate = 512
        repeat(8) { budget.pace(32 * 1024) {} }
        assertEquals(1_500_000_000L, now)
        rate = 0
        budget.pace(1024 * 1024) {}
        assertEquals(1_500_000_000L, now)
    }

    @Test fun cancellationIsCheckedWhileWaiting() {
        val budget = Bandwidth({ 256 }, { 0L }, { error("must not sleep") })
        assertThrows(InterruptedTask::class.java) { budget.pace(32 * 1024) { throw InterruptedTask() } }
    }

    @Test fun invalidSettingsAreRejected() {
        assertThrows(IllegalArgumentException::class.java) { TransferLimits(parallel = 0) }
        assertThrows(IllegalArgumentException::class.java) { TransferLimits(uploadKiB = -1) }
        assertEquals(2, TransferLimits().parallel)
    }
}
