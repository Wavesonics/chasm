package io.github.charlietap.chasm.runtime.exception

import io.github.charlietap.chasm.InternalChasmApi
import io.github.charlietap.chasm.runtime.diagnostic.FailedMemoryAccess
import io.github.charlietap.chasm.runtime.error.InvocationError

@InternalChasmApi
class InvocationException(val error: InvocationError) : Exception() {

    /** Recorded only by the traceable dispatch loop used when trap diagnostics are enabled. */
    var faultIp: Int = UNKNOWN_FAULT_IP
        private set

    // Recorded by compiled code when a memory access fails, which the interpreter instead reads from its frame.
    var memoryAccess: FailedMemoryAccess? = null
        private set

    // Pairs of frame pointer and entry IP, innermost first, for each interpreter entry into compiled code the
    // exception passed through, so a trap can walk past compiled frames, which keep no activation headers.
    var compiledEntries: IntArray = NO_ENTRIES
        private set

    var failedAddress: Long = NO_FAILED_ADDRESS
        private set

    var compiledEntryCount: Int = 0
        private set

    // Pairs of function address and compiled instruction, innermost first, for code whose frames no platform stack trace
    // shows. A pair starting with [ENTERED_COMPILED_CODE] ends those of each entry the interpreter made.
    private var compiledFrames: IntArray = NO_ENTRIES

    var compiledFrameCount: Int = 0
        private set

    fun compiledFrameAddress(index: Int): Int = compiledFrames[index * 2]

    fun compiledFramePosition(index: Int): Int = compiledFrames[index * 2 + 1]

    fun ranCompiled(address: Int, position: Int): InvocationException {
        if (compiledFrames.size < (compiledFrameCount + 1) * 2) {
            compiledFrames = compiledFrames.copyOf(maxOf(INITIAL_ENTRIES, compiledFrames.size * 2))
        }
        compiledFrames[compiledFrameCount * 2] = address
        compiledFrames[compiledFrameCount * 2 + 1] = position
        compiledFrameCount++
        return this
    }

    fun at(ip: Int): InvocationException {
        if (faultIp == UNKNOWN_FAULT_IP) faultIp = ip
        return this
    }

    fun failedAccess(access: FailedMemoryAccess): InvocationException {
        if (memoryAccess == null) memoryAccess = access
        return this
    }

    fun failedAtAddress(address: Int): InvocationException {

        if (failedAddress == NO_FAILED_ADDRESS) {
            failedAddress = address.toLong() and 0xFFFF_FFFFL
        }

        return this
    }

    fun leftCompiledEntry(fp: Int, entryIp: Int): InvocationException {
        if (compiledEntries.size < (compiledEntryCount + 1) * 2) {
            compiledEntries = compiledEntries.copyOf(maxOf(INITIAL_ENTRIES, compiledEntries.size * 2))
        }
        compiledEntries[compiledEntryCount * 2] = fp
        compiledEntries[compiledEntryCount * 2 + 1] = entryIp
        compiledEntryCount++
        return this
    }

    companion object {
        const val UNKNOWN_FAULT_IP = -1
        const val ENTERED_COMPILED_CODE = -1
        const val NO_FAILED_ADDRESS = -1L
        private val NO_ENTRIES = IntArray(0)
        private const val INITIAL_ENTRIES = 8
    }
}
