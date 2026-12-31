package io.github.charlietap.chasm.native

import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

actual fun environmentVariable(name: String): String? = System.getenv(name)

actual fun afterDelay(
    milliseconds: Int,
    action: () -> Unit,
): () -> Unit {
    val running = CompletableFuture.runAsync(action, CompletableFuture.delayedExecutor(milliseconds.toLong(), TimeUnit.MILLISECONDS))
    return { running.get() }
}
