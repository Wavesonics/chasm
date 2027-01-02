package io.github.charlietap.chasm.native

actual fun mappingAt(address: Long): Mapping = linuxMappingAt(address)
