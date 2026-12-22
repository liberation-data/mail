package org.liberationdata.mail

import java.util.concurrent.CompletableFuture

/**
 * [block] on a thread of its own, for a test to wait on. Not `CompletableFuture.supplyAsync`'s common pool: where the
 * JVM sees one or two CPUs (a CPU quota, a small CI runner) that pool has one thread, and a second task waits there
 * behind a first that blocks, as a send held at its APPEND does (#346).
 */
fun <T> aside(block: () -> T): CompletableFuture<T> {
    val future = CompletableFuture<T>()
    Thread.ofPlatform().daemon().name("test aside").start {
        try {
            future.complete(block())
        } catch (e: Throwable) {
            future.completeExceptionally(e)
        }
    }
    return future
}
