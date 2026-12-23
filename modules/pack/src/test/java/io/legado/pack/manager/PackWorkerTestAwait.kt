package io.legado.pack.manager

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport

/**
 * Test-only bounded condition waits used by the pack worker / manager interleaving
 * tests (batch 9, W3-T). They wait for a fact set by the code under test (a JVM
 * thread state, a counter) and never assume timing: they poll without sleeping
 * against the clock and fail by returning false once the bound is exhausted.
 */
internal fun awaitThreadState(thread: Thread, vararg states: Thread.State): Boolean {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
    while (System.nanoTime() < deadline) {
        if (thread.state in states) return true
        LockSupport.parkNanos(50_000L)
    }
    return thread.state in states
}

/** Waits (bounded) until [condition] holds; polls without assuming any timing. */
internal fun awaitCondition(condition: () -> Boolean): Boolean {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
    while (System.nanoTime() < deadline) {
        if (condition()) return true
        LockSupport.parkNanos(50_000L)
    }
    return condition()
}

/** The only thread states a caller blocked inside `Future.get` can be observed in. */
internal val WAITING_ON_JOB: Array<Thread.State> =
    arrayOf(Thread.State.WAITING, Thread.State.TIMED_WAITING)
