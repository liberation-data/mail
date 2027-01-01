package org.liberationdata.mail.accounts

import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/**
 * When something happened in a run of the service, for the app to tell a sign-in after a sign-out from one before it,
 * however late it hears of either (#844): the [n]th thing of the run [run], which started at [started] (milliseconds).
 * Of one run, the greater [n] is later; of two, the one that started later. Two that say they started at once aren't told
 * apart, so neither is later (the app's `later`, in src/accounts.ts and electron/page-copies.cjs).
 */
data class RunTime(val started: Long, val run: String, val n: Long)

/** The times of one run of the service, each later than those before. */
class RunClock(started: Long = System.currentTimeMillis(), run: String = UUID.randomUUID().toString()) {
    /** Before all others. */
    val start = RunTime(started, run, 0)
    private val last = AtomicLong()

    /** The latest given: what happens from here on is later. */
    fun now(): RunTime = start.copy(n = last.get())

    fun next(): RunTime = start.copy(n = last.incrementAndGet())
}
