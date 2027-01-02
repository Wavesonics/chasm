package io.github.charlietap.chasm.native

import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.alloc
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import platform.posix.getenv
import platform.posix.pthread_attr_destroy
import platform.posix.pthread_attr_init
import platform.posix.pthread_attr_setstacksize
import platform.posix.pthread_attr_t
import platform.posix.pthread_create
import platform.posix.pthread_join
import platform.posix.pthread_tVar
import platform.posix.setenv
import platform.posix.unsetenv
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

actual fun withSetting(
    name: String,
    value: String,
    action: () -> Unit,
) {
    val variable = name.uppercase().replace('.', '_')
    setenv(variable, value, 1)
    try {
        action()
    } finally {
        unsetenv(variable)
    }
}

private class Running(
    val action: () -> Unit,
) {
    var outcome: Result<Unit>? = null
}

actual fun onStackOf(
    bytes: Int,
    action: () -> Unit,
) = memScoped {
    val running = Running(action)
    val reference = StableRef.create(running)
    val attributes = alloc<pthread_attr_t>()
    val thread = alloc<pthread_tVar>()
    pthread_attr_init(attributes.ptr)
    pthread_attr_setstacksize(attributes.ptr, bytes.convert())
    val main = staticCFunction { argument: COpaquePointer? ->
        val target = argument!!.asStableRef<Running>().get()
        target.outcome = runCatching(target.action)
        null as COpaquePointer?
    }
    check(pthread_create(thread.ptr, attributes.ptr, main, reference.asCPointer()) == 0) { "cannot start a thread" }
    pthread_join(thread.value, null)
    pthread_attr_destroy(attributes.ptr)
    reference.dispose()
    checkNotNull(running.outcome).getOrThrow()
}
