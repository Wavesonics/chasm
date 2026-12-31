package io.github.charlietap.chasm.native

import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readString

enum class Access { NONE, READ_WRITE, OTHER }

/** A run of this process's addresses, up to [end], that all have the same [access]. */
class Mapping(
    val end: Long,
    val access: Access,
)

expect fun mappingAt(address: Long): Mapping

internal fun linuxMappingAt(address: Long): Mapping = SystemFileSystem.source(Path("/proc/self/maps")).buffered()
    .use { source -> source.readString() }
    .lines()
    .filter(String::isNotEmpty)
    .firstNotNullOf { line ->
        val (start, end) = line.substringBefore(' ').split('-').map { bound -> bound.toULong(16).toLong() }
        val access = when (line.substringAfter(' ').take(4)) {
            "---p" -> Access.NONE
            "rw-p" -> Access.READ_WRITE
            else -> Access.OTHER
        }
        if (address in start until end) Mapping(end, access) else null
    }
