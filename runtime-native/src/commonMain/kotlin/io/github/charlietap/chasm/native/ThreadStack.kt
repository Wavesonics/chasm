package io.github.charlietap.chasm.native

/**
 * The part of a thread's stack generated code may use. What is beneath [floor] is for the runtime and host functions it
 * calls, and for the pages a JVM protects there.
 */
internal class ThreadStack(
    val floor: Long,
    val end: Long,
) {
    val isKnown: Boolean get() = this !== Unknown

    companion object {
        // Addresses are compared unsigned, so everything is within this.
        val Unknown = ThreadStack(0L, -1L)

        fun of(
            lowest: Long,
            bytes: Long,
        ): ThreadStack = if (lowest == 0L || bytes <= 0L) {
            Unknown
        } else {
            val reserve = maxOf(bytes / 4, minOf(MINIMUM_RESERVE, bytes / 2)).coerceAtMost(MAXIMUM_RESERVE)
            ThreadStack(lowest + reserve, lowest + bytes)
        }

        private const val MINIMUM_RESERVE = 128L shl 10
        private const val MAXIMUM_RESERVE = 256L shl 10
    }
}

/** More than glibc and musl need for a pthread_attr_t. */
internal const val THREAD_ATTRIBUTES_BYTES = 128
