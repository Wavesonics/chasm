package io.github.charlietap.chasm.native.benchmark

import io.github.charlietap.chasm.embedding.dsl.imports
import io.github.charlietap.chasm.embedding.invoke
import io.github.charlietap.chasm.embedding.module
import io.github.charlietap.chasm.embedding.shapes.Store
import io.github.charlietap.chasm.embedding.shapes.expect
import io.github.charlietap.chasm.host.readI32
import io.github.charlietap.chasm.host.readI64
import io.github.charlietap.chasm.host.writeI32
import io.github.charlietap.chasm.host.writeI64
import kotlin.random.Random
import kotlin.time.measureTime
import kotlin.time.measureTimedValue

private const val WORDS_PER_PARAGRAPH = 43
private const val ENV = "extism:host/env"

/** Checks generated text with the Harper plugin, [checks] times per way, and compares what each way reports. */
internal fun harper(
    bytes: ByteArray,
    paragraphs: Int,
    checks: Int,
    only: String?,
) {
    val module = module(bytes).expect("module did not decode")
    val request = request(paragraphs)
    val outputs = ways(module).filter { way -> only == null || way.name == only }.map { way ->
        val name = way.name
        val kernel = Kernel(request)
        val store = way.store()
        val (instance, starting) = measureTimedValue { way.instance(store, kernel.imports(store)) }
        println("$name: instantiated in $starting")
        repeat(checks) { check ->
            kernel.reset()
            val elapsed = measureTime { invoke(store, instance, "diagnose").expect("check failed") }
            println("$name: check ${check + 1} took $elapsed")
        }
        val output = kernel.output.decodeToString()
        println("$name: ${output.length} characters of output, hash ${output.hashCode()}, ${output.take(OUTPUT_SHOWN)}")
        output
    }
    check(outputs.distinct().size == 1) { "the outputs differ" }
}

/** As much of Extism's host functions as the plugin imports. */
private class Kernel(
    private val input: ByteArray,
) {
    private var memory = ByteArray(1 shl 16)
    private var top = FIRST_OFFSET
    var output = ByteArray(0)
        private set

    fun reset() {
        memory.fill(0)
        top = FIRST_OFFSET
        output = ByteArray(0)
    }

    private fun word(
        from: ByteArray,
        offset: Int,
    ): Long = (0 until Long.SIZE_BYTES).fold(0L) { word, index -> word or ((from[offset + index].toLong() and 0xFF) shl (index * Byte.SIZE_BITS)) }

    fun imports(store: Store) = imports(store) {
        function {
            moduleName = ENV
            entityName = "alloc"
            type {
                params { i64() }
                results { i64() }
            }
            reference { parameters, results ->
                val start = top
                top += (parameters.readI64(0).toInt() + 7) / 8 * 8
                while (top > memory.size) memory = memory.copyOf(memory.size * 2)
                results.writeI64(0, start.toLong())
            }
        }
        function {
            moduleName = ENV
            entityName = "store_u64"
            type {
                params {
                    i64()
                    i64()
                }
            }
            reference { parameters, _ ->
                val offset = parameters.readI64(0).toInt()
                val value = parameters.readI64(1)
                repeat(Long.SIZE_BYTES) { index -> memory[offset + index] = (value ushr (index * Byte.SIZE_BITS)).toByte() }
            }
        }
        function {
            moduleName = ENV
            entityName = "store_u8"
            type {
                params {
                    i64()
                    i32()
                }
            }
            reference { parameters, _ -> memory[parameters.readI64(0).toInt()] = parameters.readI32(1).toByte() }
        }
        function {
            moduleName = ENV
            entityName = "error_set"
            type { params { i64() } }
            reference { parameters, _ -> println("plugin error: ${memory.decodeToString(parameters.readI64(0).toInt(), top)}") }
        }
        function {
            moduleName = ENV
            entityName = "input_length"
            type { results { i64() } }
            reference { _, results -> results.writeI64(0, input.size.toLong()) }
        }
        function {
            moduleName = ENV
            entityName = "input_load_u64"
            type {
                params { i64() }
                results { i64() }
            }
            reference { parameters, results -> results.writeI64(0, word(input, parameters.readI64(0).toInt())) }
        }
        function {
            moduleName = ENV
            entityName = "input_load_u8"
            type {
                params { i64() }
                results { i32() }
            }
            reference { parameters, results -> results.writeI32(0, input[parameters.readI64(0).toInt()].toInt() and 0xFF) }
        }
        function {
            moduleName = ENV
            entityName = "output_set"
            type {
                params {
                    i64()
                    i64()
                }
            }
            reference { parameters, _ ->
                val start = parameters.readI64(0).toInt()
                output = memory.copyOfRange(start, start + parameters.readI64(1).toInt())
            }
        }
        // Succeeds without writing anything, so that every run hashes alike.
        function {
            moduleName = "wasi_snapshot_preview1"
            entityName = "random_get"
            type {
                params {
                    i32()
                    i32()
                }
                results { i32() }
            }
            reference { _, results -> results.writeI32(0, 0) }
        }
    }

    private companion object {
        const val FIRST_OFFSET = 8
    }
}

/** Sentences of common words in a repeatable order, with enough mistakes in them to be reported. */
private fun request(paragraphs: Int): ByteArray {
    val random = Random(1)
    val text = List(paragraphs) {
        List(WORDS_PER_PARAGRAPH) { VOCABULARY[random.nextInt(VOCABULARY.size)] }
            .chunked(SENTENCE_WORDS)
            .joinToString(" ") { words -> words.joinToString(" ").replaceFirstChar(Char::uppercase) + "." }
    }
    return """{"diagnostics":"grammar","language":"en-US","project":"Benchmark","settings":{},"paragraphs":[${text.joinToString(",") { "\"$it\"" }}]}"""
        .encodeToByteArray()
}

private val VOCABULARY = (
    "the a an of to in and but she he they it was were is had has have went walked looked said thought old small quiet house river " +
        "door window morning night light their there your you could should would of then than more less very really apple hour garden " +
        "letter road city never always almost before after under over between who whom which that this these those ran saw took given"
).split(" ")

private const val SENTENCE_WORDS = 11
private const val OUTPUT_SHOWN = 160
