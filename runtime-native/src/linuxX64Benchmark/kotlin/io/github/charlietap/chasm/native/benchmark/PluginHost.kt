package io.github.charlietap.chasm.native.benchmark

import io.github.charlietap.chasm.embedding.dsl.ImportsBuilder
import io.github.charlietap.chasm.embedding.dsl.ValueTypeListBuilder
import io.github.charlietap.chasm.embedding.dsl.imports
import io.github.charlietap.chasm.embedding.shapes.Store
import io.github.charlietap.chasm.host.HostFunction
import io.github.charlietap.chasm.host.HostParameters
import io.github.charlietap.chasm.host.HostResults
import io.github.charlietap.chasm.host.readI32
import io.github.charlietap.chasm.host.readI64
import io.github.charlietap.chasm.host.writeI32
import io.github.charlietap.chasm.host.writeI64

private const val ENV = "extism:host/env"
private const val USER = "extism:host/user"
private const val WASI = "wasi_snapshot_preview1"
private const val ALIGNMENT = 8

/** The host functions a Hammer plugin may import, answering from [resource] and [reply]. Time and randomness never change. */
internal class PluginHost(
    private val input: ByteArray,
    private val resource: (name: String) -> ByteArray? = { null },
    private val reply: (request: String) -> ByteArray = { error("no reply to $it") },
) {
    private var memory = ByteArray(1 shl 16)
    private var top = ALIGNMENT
    private val lengths = HashMap<Long, Int>()
    private var inputOffset = 0L

    var output = ByteArray(0)
        private set
    var error: String? = null
        private set
    var calls = 0L
        private set

    fun reset() {
        memory.fill(0)
        top = ALIGNMENT
        lengths.clear()
        output = ByteArray(0)
        error = null
        calls = 0
        inputOffset = write(input)
    }

    private fun allocate(length: Int): Long {
        val start = top
        top += (length + ALIGNMENT - 1) / ALIGNMENT * ALIGNMENT + ALIGNMENT
        while (top > memory.size) memory = memory.copyOf(memory.size * 2)
        lengths[start.toLong()] = length
        return start.toLong()
    }

    private fun write(bytes: ByteArray): Long = allocate(bytes.size).also { bytes.copyInto(memory, it.toInt()) }

    private fun text(offset: Long): String = memory.decodeToString(offset.toInt(), offset.toInt() + lengths.getValue(offset))

    private fun word(
        from: ByteArray,
        offset: Int,
    ): Long = (0 until Long.SIZE_BYTES).fold(0L) { word, index -> word or ((from[offset + index].toLong() and 0xFF) shl (index * Byte.SIZE_BITS)) }

    private fun storeWord(
        offset: Int,
        value: Long,
    ) = repeat(Long.SIZE_BYTES) { index -> memory[offset + index] = (value ushr (index * Byte.SIZE_BITS)).toByte() }

    fun imports(store: Store) = imports(store) {
        host(ENV, "alloc", "I", "I") { p, r -> r.writeI64(0, allocate(p.readI64(0).toInt())) }
        host(ENV, "free", "I", "") { _, _ -> }
        host(ENV, "length", "I", "I") { p, r -> r.writeI64(0, lengths[p.readI64(0)]?.toLong() ?: 0L) }
        host(ENV, "length_unsafe", "I", "I") { p, r -> r.writeI64(0, lengths[p.readI64(0)]?.toLong() ?: 0L) }
        host(ENV, "load_u8", "I", "i") { p, r -> r.writeI32(0, memory[p.readI64(0).toInt()].toInt() and 0xFF) }
        host(ENV, "load_u64", "I", "I") { p, r -> r.writeI64(0, word(memory, p.readI64(0).toInt())) }
        host(ENV, "store_u8", "Ii", "") { p, _ -> memory[p.readI64(0).toInt()] = p.readI32(1).toByte() }
        host(ENV, "store_u64", "II", "") { p, _ -> storeWord(p.readI64(0).toInt(), p.readI64(1)) }
        host(ENV, "input_offset", "", "I") { _, r -> r.writeI64(0, inputOffset) }
        host(ENV, "input_length", "", "I") { _, r -> r.writeI64(0, input.size.toLong()) }
        host(ENV, "input_load_u8", "I", "i") { p, r -> r.writeI32(0, input[p.readI64(0).toInt()].toInt() and 0xFF) }
        host(ENV, "input_load_u64", "I", "I") { p, r -> r.writeI64(0, word(input, p.readI64(0).toInt())) }
        host(ENV, "output_set", "II", "") { p, _ ->
            val start = p.readI64(0).toInt()
            output = memory.copyOfRange(start, start + p.readI64(1).toInt())
        }
        host(ENV, "error_set", "I", "") { p, _ -> error = text(p.readI64(0)) }
        host(ENV, "config_get", "I", "I") { _, r -> r.writeI64(0, 0) }
        host(ENV, "var_get", "I", "I") { _, r -> r.writeI64(0, 0) }
        host(ENV, "var_set", "II", "") { _, _ -> }
        host(ENV, "http_request", "II", "I") { _, _ -> error("the benchmark has no network") }
        host(ENV, "http_status_code", "", "i") { _, r -> r.writeI32(0, 0) }
        host(ENV, "http_headers", "", "I") { _, r -> r.writeI64(0, 0) }
        for (level in listOf("trace", "debug", "info", "warn", "error")) {
            host(ENV, "log_$level", "I", "") { p, _ -> println("plugin $level: ${text(p.readI64(0))}") }
        }
        host(USER, "hammer_dispatch", "I", "I") { p, r -> r.writeI64(0, write(reply(text(p.readI64(0))))) }
        host(USER, "hammer_resource", "I", "I") { p, r -> r.writeI64(0, resource(text(p.readI64(0)))?.let(::write) ?: 0L) }
        host(USER, "hammer_progress", "I", "") { _, _ -> }
        host(USER, "hammer_cache_get", "I", "I") { _, r -> r.writeI64(0, 0) }
        host(USER, "hammer_cache_set", "II", "") { _, _ -> }
        host(USER, "hammer_server_request", "II", "I") { _, r -> r.writeI64(0, 0) }
        host(WASI, "random_get", "ii", "i") { _, r -> r.writeI32(0, 0) }
        host(WASI, "clock_time_get", "iIi", "i") { _, r -> r.writeI32(0, 0) }
    }

    /** Declares a function whose types are a letter each: `i` for i32 and `I` for i64. */
    private fun ImportsBuilder.host(
        module: String,
        name: String,
        parameters: String,
        results: String,
        body: context(LongArray) (HostParameters, HostResults) -> Unit,
    ) = function {
        moduleName = module
        entityName = name
        type {
            params { types(parameters) }
            results { types(results) }
        }
        reference(
            HostFunction { arguments, returned ->
                calls++
                body(arguments, returned)
            },
        )
    }

    private fun ValueTypeListBuilder.types(letters: String) = letters.forEach { letter -> if (letter == 'i') i32() else i64() }
}
