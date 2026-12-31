package io.github.charlietap.chasm.native

/** What this library asks of the operating system. Sizes need not be whole pages; addresses from [reserve] are. */
internal interface OperatingSystem {

    /** Sets aside addresses that cannot be accessed yet, or returns [FAILED]. */
    fun reserve(bytes: Long): Long

    /** Makes zeros readable and writable at reserved addresses. */
    fun commit(
        address: Long,
        bytes: Long,
    ): Boolean

    /** Makes committed memory readable and executable, and no longer writable. */
    fun makeExecutable(
        address: Long,
        bytes: Long,
    ): Boolean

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

internal val operatingSystem: OperatingSystem by lazy { if (isWindows) Windows() else Posix() }
