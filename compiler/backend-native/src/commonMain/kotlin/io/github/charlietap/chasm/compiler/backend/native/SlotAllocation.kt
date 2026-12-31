package io.github.charlietap.chasm.compiler.backend.native

/** The registers that hold slots for the whole of a function. Every other slot is in its stack frame. */
internal class SlotAllocation(
    private val registers: Map<Int, Int>,
    calleeSaved: List<Int>,
) {
    /** The registers in use that a callee must give back as it found them. */
    val saved: List<Int> = registers.values.filter { register -> register in calleeSaved }.sorted()

    fun register(slot: Int): Int = registers[slot] ?: NONE

    companion object {
        const val NONE = -1

        val None = SlotAllocation(emptyMap(), emptyList())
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
    return SlotAllocation(hottest.withIndex().associate { (index, slot) -> slot to free[index] }, registers.calleeSavedSlots)
}

// Fewer uses than this do not pay for saving and restoring the register.
private const val MINIMUM_WEIGHT = 3L
