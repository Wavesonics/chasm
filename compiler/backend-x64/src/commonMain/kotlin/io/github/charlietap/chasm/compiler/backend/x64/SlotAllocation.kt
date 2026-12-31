package io.github.charlietap.chasm.compiler.backend.x64

/** The registers that hold slots for the whole of a function. Every other slot is in its stack frame. */
internal class SlotAllocation(
    private val registers: Map<Int, Int>,
) {
    /** The registers in use that a callee must give back as it found them. */
    val saved: List<Int> = registers.values.filter { register -> register in CALLEE_SAVED_SLOTS }.sorted()

    fun register(slot: Int): Int = registers[slot] ?: NONE

    companion object {
        const val NONE = -1

        val None = SlotAllocation(emptyMap())

        // RBX holds the context and R15 the memory base; RAX, RCX and RDX are scratch.
        val CALLEE_SAVED_SLOTS = listOf(R12, R13, R14, RBP)

        /** A leaf calls nothing, so these survive it without being saved. */
        val LEAF_SLOTS = listOf(RSI, RDI, R8, R9, R10, R11)
    }
}

/** Gives the slots with the highest [weights] a register each. */
internal fun allocateSlots(
    weights: LongArray,
    leaf: Boolean,
): SlotAllocation {
    val free = if (leaf) SlotAllocation.LEAF_SLOTS + SlotAllocation.CALLEE_SAVED_SLOTS else SlotAllocation.CALLEE_SAVED_SLOTS
    val hottest = weights.indices
        .filter { slot -> weights[slot] >= MINIMUM_WEIGHT }
        .sortedByDescending { slot -> weights[slot] }
        .take(free.size)
    return SlotAllocation(hottest.withIndex().associate { (index, slot) -> slot to free[index] })
}

// Fewer uses than this do not pay for saving and restoring the register.
private const val MINIMUM_WEIGHT = 3L
