package io.github.charlietap.chasm.native

import kotlinx.cinterop.toKString
import platform.posix.getenv
import platform.posix.usleep
import kotlin.native.concurrent.TransferMode
import kotlin.native.concurrent.Worker

actual fun environmentVariable(name: String): String? = getenv(name)?.toKString()

actual fun afterDelay(
    milliseconds: Int,
    action: () -> Unit,
): () -> Unit {
    val worker = Worker.start()
    val running = worker.execute(TransferMode.SAFE, { milliseconds to action }) { (delay, run) ->
        usleep(delay.toUInt() * 1000u)
        run()
    }
    return {
        running.result
        worker.requestTermination().result
    }
}
