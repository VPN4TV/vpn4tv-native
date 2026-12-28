package com.vpn4tv.app.bg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class HangWatchTest {
    @Test
    fun workThatNeverEndsIsGivenUpOnce() {
        val hung = CountDownLatch(1)
        val times = AtomicInteger()
        val watch = HangWatch(30, "test") { times.incrementAndGet(); hung.countDown() }
        assertTrue(hung.await(10, TimeUnit.SECONDS))
        assertFalse("too late", watch.end())
        assertEquals(1, times.get())
    }

    @Test
    fun workThatEndsInTimeIsLeftAlone() {
        val times = AtomicInteger()
        val watch = HangWatch(700, "test") { times.incrementAndGet() }
        assertTrue(watch.end())
        Thread.sleep(900)
        assertEquals(0, times.get())
    }
}
