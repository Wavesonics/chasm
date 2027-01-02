package io.github.charlietap.chasm.native.benchmark

import io.github.charlietap.chasm.embedding.function
import io.github.charlietap.chasm.embedding.module
import io.github.charlietap.chasm.embedding.shapes.expect
import kotlin.random.Random
import kotlin.time.measureTime
import kotlin.time.measureTimedValue

private const val WORDS_PER_PARAGRAPH = 43

/** Checks generated text with the Harper plugin, [checks] times per way, and compares what each way reports. */
internal suspend fun harper(
    bytes: ByteArray,
    paragraphs: Int,
    checks: Int,
    only: String?,
) {
    val module = module(bytes).expect("module did not decode")
    val request = request(paragraphs)
    val outputs = ways(module).filter { way -> only == null || way.name == only }.map { way ->
        val name = way.name
        val host = PluginHost(request)
        val store = way.store()
        val (instance, starting) = measureTimedValue { way.instance(store, host.imports(store)) }
        println("$name: instantiated in $starting")
        repeat(checks) { check ->
            host.reset()
            val elapsed = measureTime { function(instance, "diagnose")().expect("check failed") }
            println("$name: check ${check + 1} took $elapsed")
        }
        val output = host.output.decodeToString()
        println("$name: ${output.length} characters of output, hash ${output.hashCode()}, ${output.take(OUTPUT_SHOWN)}")
        output
    }
    check(outputs.distinct().size == 1) { "the outputs differ" }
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
internal const val OUTPUT_SHOWN = 160
