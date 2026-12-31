package io.github.charlietap.chasm.native

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import platform.posix.MAP_ANON
import platform.posix.MAP_FAILED
import platform.posix.MAP_PRIVATE
import platform.posix.PROT_EXEC
import platform.posix.PROT_READ
import platform.posix.PROT_WRITE
import platform.posix.errno
import platform.posix.memcpy
import platform.posix.mmap
import platform.posix.mprotect
import platform.posix.munmap
import kotlin.native.ref.createCleaner

/** A copy of [code] that can be run. The mapping is writable, then executable, and never both. */
internal class ExecutableMemory(
    code: ByteArray,
) {
    val address: CPointer<ByteVar>

    @Suppress("unused")
    private val cleaner: Any

    init {
        val size = code.size
        val mapping = mmap(null, size.convert(), PROT_READ or PROT_WRITE, MAP_PRIVATE or MAP_ANON, -1, 0)
        check(mapping != null && mapping != MAP_FAILED) { "cannot map $size bytes for code: errno=$errno" }
        code.usePinned { pinned -> memcpy(mapping, pinned.addressOf(0), size.convert()) }
        if (mprotect(mapping, size.convert(), PROT_READ or PROT_EXEC) != 0) {
            val error = errno
            munmap(mapping, size.convert())
            error("cannot make code executable: errno=$error")
        }
        address = mapping.reinterpret()
        cleaner = createCleaner(mapping to size) { (start, length) -> munmap(start, length.convert()) }
    }
}
