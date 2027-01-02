package io.github.charlietap.chasm.native

import java.util.concurrent.CompletableFuture
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

actual fun environmentVariable(name: String): String? = System.getenv(name)

actual fun afterDelay(
    milliseconds: Int,
    action: () -> Unit,
): () -> Unit {
    val running = CompletableFuture.runAsync(action, CompletableFuture.delayedExecutor(milliseconds.toLong(), TimeUnit.MILLISECONDS))
    return { running.get() }
}

actual fun withSetting(
    name: String,
    value: String,
    action: () -> Unit,
) {
    System.setProperty(name, value)
    try {
        action()
    } finally {
        System.clearProperty(name)
    }
}

actual fun onStackOf(
    bytes: Int,
    action: () -> Unit,
) {
    val running = FutureTask { action() }
    Thread(null, running, "small stack", bytes.toLong()).start()
    running.get()
}
