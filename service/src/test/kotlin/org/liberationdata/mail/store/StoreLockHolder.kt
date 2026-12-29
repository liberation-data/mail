package org.liberationdata.mail.store

import java.nio.file.Path
import java.time.Duration

/** A process that holds a store's lock until it is stopped, for [StoreLockTest]. */
fun main(args: Array<String>) {
    StoreLock.take(Path.of(args[0]), ::println, Duration.ZERO).use {
        println("held")
        Thread.sleep(120_000)
    }
}
