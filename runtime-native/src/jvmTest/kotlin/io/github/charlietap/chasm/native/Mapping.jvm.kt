package io.github.charlietap.chasm.native

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG

actual fun mappingAt(address: Long): Mapping = when {
    isWindows -> windowsMappingAt(address)
    isMac -> macMappingAt(address)
    else -> linuxMappingAt(address)
}

/** The kernel can describe one mapping as several, so this joins those that follow each other. */
private fun macMappingAt(address: Long): Mapping {
    var mapping = checkNotNull(macRegionAt(address)) { "nothing is mapped at $address" }
    while (true) {
        val next = macRegionAt(mapping.end) ?: return mapping
        if (next.access != mapping.access) return mapping
        mapping = next
    }
}

private fun macRegionAt(address: Long): Mapping? = Arena.ofConfined().use { arena ->
    val linker = Linker.nativeLinker()
    val lookup = linker.defaultLookup()
    val query = linker.downcallHandle(
        lookup.find("mach_vm_region").orElseThrow(),
        FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_LONG, JAVA_LONG, JAVA_INT, JAVA_LONG, JAVA_LONG, JAVA_LONG),
    )
    val task = lookup.find("mach_task_self_").orElseThrow().reinterpret(Int.SIZE_BYTES.toLong()).get(JAVA_INT, 0)
    val start = arena.allocateFrom(JAVA_LONG, address)
    val bytes = arena.allocate(JAVA_LONG)
    val information = arena.allocate(JAVA_INT, BASIC_INFORMATION_INTS.toLong())
    val count = arena.allocateFrom(JAVA_INT, BASIC_INFORMATION_INTS)
    val name = arena.allocate(JAVA_INT)
    val failure = query.invokeWithArguments(
        task,
        start.address(),
        bytes.address(),
        BASIC_INFORMATION,
        information.address(),
        count.address(),
        name.address(),
    ) as Int
    // It finds the next region if there is none at the address itself.
    if (failure != 0 || start.get(JAVA_LONG, 0) > address) return null
    val access = when (information.get(JAVA_INT, 0)) {
        0 -> Access.NONE
        READ_AND_WRITE -> Access.READ_WRITE
        else -> Access.OTHER
    }
    Mapping(start.get(JAVA_LONG, 0) + bytes.get(JAVA_LONG, 0), access)
}

private const val BASIC_INFORMATION = 9
private const val BASIC_INFORMATION_INTS = 9
private const val READ_AND_WRITE = 3

private fun windowsMappingAt(address: Long): Mapping = Arena.ofConfined().use { arena ->
    val function = SymbolLookup.libraryLookup("kernel32", arena).find("VirtualQuery").orElseThrow()
    val query = Linker.nativeLinker().downcallHandle(function, FunctionDescriptor.of(JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_LONG))
    val information = arena.allocate(INFORMATION_BYTES, Long.SIZE_BYTES.toLong())
    val written = query.invokeWithArguments(address, information.address(), INFORMATION_BYTES) as Long
    check(written == INFORMATION_BYTES) { "cannot query $address" }

    val state = information.get(JAVA_INT, STATE)
    val access = when {
        state == MEM_RESERVE -> Access.NONE
        state == MEM_COMMIT && information.get(JAVA_INT, PROTECT) == PAGE_READWRITE -> Access.READ_WRITE
        else -> Access.OTHER
    }
    Mapping(information.get(JAVA_LONG, BASE) + information.get(JAVA_LONG, REGION_BYTES), access)
}

// The layout of MEMORY_BASIC_INFORMATION in a 64-bit process.
private const val INFORMATION_BYTES = 48L
private const val BASE = 0L
private const val REGION_BYTES = 24L
private const val STATE = 32L
private const val PROTECT = 36L

private const val MEM_COMMIT = 0x1000
private const val MEM_RESERVE = 0x2000
private const val PAGE_READWRITE = 0x04
