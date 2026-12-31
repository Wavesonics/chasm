package io.github.charlietap.chasm.native

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG

actual fun mappingAt(address: Long): Mapping = if (isWindows) windowsMappingAt(address) else linuxMappingAt(address)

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
