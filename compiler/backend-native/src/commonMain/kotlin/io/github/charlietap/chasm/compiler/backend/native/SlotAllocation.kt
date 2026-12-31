package io.github.charlietap.chasm.compiler.backend.native

/** The registers that hold slots for the whole of a function. Every other slot is in its stack frame. */
internal class SlotAllocation(
    private val registers: Map<Int, Int>,
    /** The registers the function must give back as it found them. */
    val saved: List<Int>,
) {

    fun register(slot: Int): Int = registers[slot] ?: NONE

    companion object {
        const val NONE = -1

        val None = SlotAllocation(emptyMap(), emptyList())

        /**
         * For a function with handlers. Whatever its callees put in registers is still there when one of them throws, so it
         * keeps nothing in them itself, and saves them for its caller.
         */
        fun guarded(registers: Registers) = SlotAllocation(emptyMap(), registers.calleeSavedSlots)
    }
}

/** Gives the slots with the highest [weights] a register each. */
internal fun allocateSlots(
    registers: Registers,
    weights: LongArray,
    leaf: Boolean,
): SlotAllocation {
    val free = if (leaf) registers.leafSlots + registers.calleeSavedSlots else registers.calleeSavedSlots
    val hottest = weights.indices
        .filter { slot -> weights[slot] >= MINIMUM_WEIGHT }
        .sortedByDescending { slot -> weights[slot] }
        .take(free.size)
    val used = free.take(hottest.size)
    return SlotAllocation(hottest.zip(used).toMap(), used.filter { register -> register in registers.calleeSavedSlots }.sorted())
}

// Fewer uses than this do not pay for saving and restoring the register.
private const val MINIMUM_WEIGHT = 3L
