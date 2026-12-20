package org.fossify.messages.receivers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class ScheduledMessageReceiverTest {

    @Test
    fun dispatchSynchronously_executesActionAndReturnsOnSuccess() {
        val runs = AtomicInteger(0)
        ScheduledMessageReceiver.dispatchSynchronously(
            post = { runnable ->
                runnable.run()
                true
            },
            action = { runs.incrementAndGet() },
            messageId = 1L,
        )
        assertEquals(1, runs.get())
    }

    @Test
    fun dispatchSynchronously_throwsWhenPostReturnsFalse() {
        try {
            ScheduledMessageReceiver.dispatchSynchronously(
                post = { false },
                action = {},
                messageId = 2L,
            )
            fail("Expected IllegalStateException when post returns false")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("messageId=2"))
        }
    }

    @Test
    fun dispatchSynchronously_propagatesActionException() {
        val expected = RuntimeException("SMS send failed")
        try {
            ScheduledMessageReceiver.dispatchSynchronously(
                post = { runnable ->
                    runnable.run()
                    true
                },
                action = { throw expected },
                messageId = 3L,
            )
            fail("Expected RuntimeException to propagate")
        } catch (e: RuntimeException) {
            assertEquals("SMS send failed", e.message)
        }
    }

    @Test
    fun dispatchSynchronously_skipsLateExecutionAfterTimeout() {
        var captured: Runnable? = null
        val executed = AtomicBoolean(false)
        try {
            ScheduledMessageReceiver.dispatchSynchronously(
                post = { runnable ->
                    captured = runnable
                    true
                },
                action = { executed.set(true) },
                messageId = 4L,
                timeoutMs = 20L,
            )
            fail("Expected timeout IllegalStateException")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("before scheduled message dispatch started"))
        }

        // Running the queued runnable after timeout must be a no-op to avoid duplicate sends.
        captured!!.run()
        assertFalse(executed.get())
    }

    @Test
    fun dispatchSynchronously_waitsForInFlightActionBeforeReturning() {
        val finished = AtomicBoolean(false)
        val started = CountDownLatch(1)
        val completed = ScheduledMessageReceiver.dispatchSynchronously(
            post = { runnable ->
                Thread(runnable).start()
                started.await()
                true
            },
            action = {
                started.countDown()
                Thread.sleep(60L)
                finished.set(true)
            },
            messageId = 5L,
            timeoutMs = 15L,
            runningGraceTimeoutMs = 2_000L,
        )
        assertTrue(completed)
        assertTrue(finished.get())
    }

    @Test
    fun dispatchSynchronously_defersCleanupToLateSuccessWhenInFlightExceedsGraceTimeout() {
        val started = CountDownLatch(1)
        val allowFinish = CountDownLatch(1)
        val lateSuccessCalled = CountDownLatch(1)
        val lateSuccessCount = AtomicInteger(0)

        val completedInTime = ScheduledMessageReceiver.dispatchSynchronously(
            post = { runnable ->
                Thread(runnable).start()
                started.await()
                true
            },
            action = {
                started.countDown()
                allowFinish.await()
            },
            messageId = 6L,
            timeoutMs = 15L,
            runningGraceTimeoutMs = 20L,
            onLateSuccess = {
                lateSuccessCount.incrementAndGet()
                lateSuccessCalled.countDown()
            },
        )
        assertFalse(completedInTime)
        allowFinish.countDown()
        assertTrue(lateSuccessCalled.await(2, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(1, lateSuccessCount.get())
    }

    @Test
    fun dispatchSynchronously_invokesOnLateFailureWhenInFlightExceedsGraceTimeoutAndThrows() {
        val started = CountDownLatch(1)
        val allowFail = CountDownLatch(1)
        val lateFailureCalled = CountDownLatch(1)
        val lateSuccessCalled = AtomicBoolean(false)
        var capturedError: Throwable? = null

        val completedInTime = ScheduledMessageReceiver.dispatchSynchronously(
            post = { runnable ->
                Thread(runnable).start()
                started.await()
                true
            },
            action = {
                started.countDown()
                allowFail.await()
                throw RuntimeException("Late SMS send failure")
            },
            messageId = 7L,
            timeoutMs = 15L,
            runningGraceTimeoutMs = 20L,
            onLateSuccess = { lateSuccessCalled.set(true) },
            onLateFailure = { err ->
                capturedError = err
                lateFailureCalled.countDown()
            },
        )
        assertFalse(completedInTime)
        allowFail.countDown()
        assertTrue(lateFailureCalled.await(2, java.util.concurrent.TimeUnit.SECONDS))
        assertFalse(lateSuccessCalled.get())
        assertEquals("Late SMS send failure", capturedError?.message)
    }

    @Test
    fun dispatchSynchronously_handlesFailureExactlyOnceUnderTimeoutRace() {
        repeat(50) { i ->
            val started = CountDownLatch(1)
            val lateFailureDone = CountDownLatch(1)
            val lateFailureCount = AtomicInteger(0)
            var waiterThrew = false
            val completed = try {
                ScheduledMessageReceiver.dispatchSynchronously(
                    post = { runnable ->
                        Thread(runnable).start()
                        started.await()
                        true
                    },
                    action = {
                        started.countDown()
                        Thread.sleep(2L)
                        throw RuntimeException("Race failure $i")
                    },
                    messageId = 100L + i,
                    timeoutMs = 0L,
                    runningGraceTimeoutMs = 2L,
                    onLateFailure = {
                        lateFailureCount.incrementAndGet()
                        lateFailureDone.countDown()
                    },
                )
            } catch (e: RuntimeException) {
                waiterThrew = true
                false
            }
            if (!waiterThrew && !completed) {
                assertTrue(lateFailureDone.await(2, java.util.concurrent.TimeUnit.SECONDS))
            }
            val totalReports = (if (waiterThrew) 1 else 0) + lateFailureCount.get()
            assertEquals("Iteration $i reported failure $totalReports times", 1, totalReports)
        }
    }
}
