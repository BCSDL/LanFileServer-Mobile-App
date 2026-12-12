package com.jetbrains.kmpapp.downloads

import java.util.concurrent.TimeUnit

data class TransferLimits(val parallel: Int = 2, val uploadKiB: Int = 0, val downloadKiB: Int = 0) {
    init {
        require(parallel in 1..4)
        require(uploadKiB in rates && downloadKiB in rates)
    }

    companion object {
        val rates = listOf(0, 256, 512, 1024, 2048, 5120, 10240, 20480, 51200)
    }
}

/** 同方向所有任务共用一个时钟。只锁定时间片的分配，等待时不持锁。 */
internal class Bandwidth(
    private val rateKiB: () -> Int,
    private val clock: () -> Long = System::nanoTime,
    private val sleep: (Long) -> Unit = { TimeUnit.NANOSECONDS.sleep(it) },
) {
    private var deadline = 0L
    private var rate = 0

    fun pace(bytes: Int, active: () -> Unit) {
        val end = synchronized(this) {
            val limit = rateKiB()
            if (limit == 0) {
                rate = 0
                return
            }
            val now = clock()
            if (rate != limit) deadline = now
            rate = limit
            deadline = maxOf(deadline, now) + bytes * 1_000_000_000L / (limit * 1024L)
            deadline
        }
        while (true) {
            active()
            val remaining = end - clock()
            if (remaining <= 0 || rateKiB() == 0) return
            sleep(minOf(remaining, 100_000_000L))
        }
    }
}
