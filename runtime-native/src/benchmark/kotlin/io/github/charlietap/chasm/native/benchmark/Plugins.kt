package io.github.charlietap.chasm.native.benchmark

import io.github.charlietap.chasm.embedding.function
import io.github.charlietap.chasm.embedding.module
import io.github.charlietap.chasm.embedding.shapes.expect
import io.github.charlietap.chasm.embedding.value.NumberValue
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlin.time.Duration
import kotlin.time.measureTimedValue

private const val CALLS = 3

/**
 * Runs each case in [directory], or only [name], every way its plugin can run, and compares the outputs. A case is a
 * directory made by `hammer-cases.py`: `plugin.wasm`, `export`, `input`, `resources/` and `replies/`.
 */
internal suspend fun plugins(
    directory: String,
    name: String?,
    way: String?,
) {
    val cases = SystemFileSystem.list(Path(directory)).sortedBy { it.name }.filter { name == null || it.name == name }
    check(cases.isNotEmpty()) { "no cases in $directory" }
    val differing = cases.filterNot { case -> sameEveryWay(case, way) }
    check(differing.isEmpty()) { "the outputs differ: ${differing.map { it.name }}" }
}

private suspend fun sameEveryWay(
    case: Path,
    only: String?,
): Boolean {
    val module = module(read("$case/plugin.wasm")).expect("module did not decode")
    val export = read("$case/export").decodeToString().trim()
    val outputs = ways(module, HAMMER_CONFIG).filter { way -> only == null || way.name == only }.map { way ->
        val host = PluginHost(
            input = read("$case/input"),
            resource = { file -> Path("$case/resources/$file").takeIf(SystemFileSystem::exists)?.let { read(it.toString()) } },
            reply = { request -> reply(case, request) },
        )
        val store = way.store()
        val (instance, starting) = measureTimedValue {
            way.instance(store, host.imports(store)).also { instance ->
                val initializers = module.exports.map { it.name }.filter { it == "_initialize" || it == "__wasm_call_ctors" }
                initializers.take(1).forEach { function(instance, it)().expect("initializing failed") }
            }
        }
        val times = mutableListOf<Duration>()
        repeat(CALLS) {
            host.reset()
            val (results, elapsed) = measureTimedValue { function(instance, export)().expect("$case failed") }
            check((results.single() as NumberValue.I32).value == 0) { "${case.name} failed: ${host.error}" }
            times += elapsed
        }
        println("${case.name}\t${way.name}\tstart $starting\tcalls $times\t${host.calls} host calls\t${host.output.size} bytes, hash ${host.output.contentHashCode()}")
        println("${case.name}\t${way.name}\t${host.output.decodeToString().take(OUTPUT_SHOWN)}")
        host.output.contentHashCode()
    }
    return outputs.distinct().size == 1
}

/** The reply for the operation [request] names, and the id it gives when there is one for that. */
private fun reply(
    case: Path,
    request: String,
): ByteArray {
    val operation = OPERATION.find(request)?.groupValues?.get(1) ?: error("not an operation: $request")
    val id = ID.find(request)?.groupValues?.get(1)
    return listOfNotNull(id?.let { "$operation-$it" }, operation)
        .map { Path("$case/replies/$it.json") }
        .firstOrNull(SystemFileSystem::exists)
        ?.let { read(it.toString()) }
        ?: error("${case.name} has no reply to $request")
}

private val OPERATION = Regex("\"operation\":\"([^\"]+)\"")
private val ID = Regex("\"id\":(\\d+)")
