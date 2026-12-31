package io.github.charlietap.chasm.native.benchmark

import com.github.michaelbull.result.getOrThrow
import io.github.charlietap.chasm.compiler.frontend.ModuleCompiler
import io.github.charlietap.chasm.config.StoreConfig
import io.github.charlietap.chasm.embedding.addFuel
import io.github.charlietap.chasm.embedding.dsl.imports
import io.github.charlietap.chasm.embedding.invoke
import io.github.charlietap.chasm.embedding.module
import io.github.charlietap.chasm.embedding.shapes.Import
import io.github.charlietap.chasm.embedding.shapes.Instance
import io.github.charlietap.chasm.embedding.shapes.Module
import io.github.charlietap.chasm.embedding.shapes.Store
import io.github.charlietap.chasm.embedding.shapes._module
import io.github.charlietap.chasm.embedding.shapes.expect
import io.github.charlietap.chasm.embedding.store
import io.github.charlietap.chasm.host.writeI64
import io.github.charlietap.chasm.native.NativeCompilation
import io.github.charlietap.chasm.native.compile
import io.github.charlietap.chasm.runtime.value.NumberValue
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import kotlin.system.exitProcess
import kotlin.time.Clock
import kotlin.time.measureTime
import kotlin.time.measureTimedValue
import io.github.charlietap.chasm.embedding.instance as interpretedInstance
import io.github.charlietap.chasm.native.instance as nativeInstance

/** `gap <module>` says what stops a module compiling; `coremark <module>` scores it interpreted and compiled; `harper` times Harper. */
fun main(args: Array<String>) {
    when (args.firstOrNull()) {
        "gap" -> gap(read(args[1]))
        "coremark" -> coremark(read(args[1]))
        "harper" -> harper(read(args[1]), args[2].toInt(), args[3].toInt(), args.getOrNull(4))
        else -> {
            println("usage: benchmark gap|coremark <module>, or benchmark harper <module> <paragraphs> <checks> [way]")
            exitProcess(2)
        }
    }
}

internal fun read(path: String): ByteArray = SystemFileSystem.source(Path(path)).buffered().use { source -> source.readByteArray() }

/** A way to run a module. The compiled ones fail if the module would fall back. */
internal class Way(
    val name: String,
    private val metered: Boolean,
    private val instantiate: (Store, List<Import>) -> Instance,
) {
    fun store(): Store = store(StoreConfig(meterFuel = metered)).also { store -> if (metered) addFuel(store, Long.MAX_VALUE).expect("no fuel to add") }

    fun instance(
        store: Store,
        imports: List<Import>,
    ): Instance = instantiate(store, imports)
}

internal fun ways(module: Module): List<Way> {
    fun compiled(
        name: String,
        allocateRegisters: Boolean,
        metered: Boolean,
    ): Way {
        val (compilation, elapsed) = measureTimedValue { compile(module, allocateRegisters, metered) }
        println("$name: compiled in $elapsed, ${(compilation as? NativeCompilation.Compiled)?.codeBytes} bytes of code")
        return Way(name, metered) { store, imports ->
            nativeInstance(store, module, imports, compilation = compilation) { reasons -> error("fell back: $reasons") }.expect("instantiation failed")
        }
    }
    return listOf(
        compiled("native", allocateRegisters = true, metered = false),
        compiled("native, no registers", allocateRegisters = false, metered = false),
        compiled("native, metered", allocateRegisters = true, metered = true),
        Way("interpreter", metered = false) { store, imports -> interpretedInstance(store, module, imports).expect("instantiation failed") },
    )
}

private fun gap(bytes: ByteArray) {
    val (module, decoding) = measureTimedValue { module(bytes).expect("module did not decode") }
    val (compilation, compiling) = measureTimedValue { compile(module) }
    val frontEnd = measureTime { ModuleCompiler(module._module()).getOrThrow { failure -> IllegalStateException(failure.toString()) } }
    println("decoded in $decoding, compiled in $compiling, about $frontEnd of it in the front end")
    when (compilation) {
        is NativeCompilation.Compiled -> println("supported: ${compilation.codeBytes} bytes of code")
        is NativeCompilation.Unsupported -> {
            println("${compilation.functions} functions use something unsupported")
            compilation.reasons.entries.sortedByDescending { it.value }.forEach { (reason, count) -> println("$count\t$reason") }
        }
    }
}

private fun coremark(bytes: ByteArray) {
    for (way in ways(module(bytes).expect("module did not decode"))) {
        val store = way.store()
        val imports = imports(store) {
            function {
                moduleName = "env"
                entityName = "clock_ms"
                type { results { i64() } }
                reference { _, results -> results.writeI64(0, Clock.System.now().toEpochMilliseconds()) }
            }
        }
        val score = invoke(store, way.instance(store, imports), "run").expect("run failed").first() as NumberValue.F32
        println("${way.name}: CoreMark ${score.value}")
    }
}
