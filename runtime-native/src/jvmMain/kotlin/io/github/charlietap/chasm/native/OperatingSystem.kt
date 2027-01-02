package io.github.charlietap.chasm.native

import io.github.charlietap.chasm.ffm.ForeignCalls

/** What this library asks of the operating system. Sizes need not be whole pages; addresses from [reserve] are. */
internal interface OperatingSystem {

    /** Sets aside addresses that cannot be accessed yet, or returns [FAILED]. */
    fun reserve(bytes: Long): Long

    /** Makes zeros readable and writable at reserved addresses. */
    fun commit(
        address: Long,
        bytes: Long,
    ): Boolean

    /** Copies [code] to memory where it can be run and not written to, or returns [FAILED]. */
    fun mapCode(code: ByteArray): Long

    /** Frees everything that [reserve] set aside, given what it was asked for and returned. */
    fun release(
        address: Long,
        bytes: Long,
    )

    /** The stack of the platform thread this runs on. */
    fun currentStack(): ThreadStack

    companion object {
        const val FAILED = 0L
    }
}

internal val isWindows: Boolean get() = System.getProperty("os.name").startsWith("Windows")

internal val isMac: Boolean get() = System.getProperty("os.name").startsWith("Mac")

internal val operatingSystem: OperatingSystem by lazy {
    when {
        isWindows -> Windows()
        isMac -> MacOs()
        else -> Linux()
    }
}

/** Copies [code] to memory that can be written to at first, and that [makeExecutable] then changes. */
internal inline fun OperatingSystem.mapThenProtect(
    code: ByteArray,
    makeExecutable: (address: Long, bytes: Long) -> Boolean,
): Long {
    val bytes = code.size.toLong()
    val address = reserve(bytes)
    if (address == OperatingSystem.FAILED) return OperatingSystem.FAILED
    if (commit(address, bytes)) {
        ForeignCalls.copy(code, address)
        if (makeExecutable(address, bytes)) return address
    }
    release(address, bytes)
    return OperatingSystem.FAILED
}
