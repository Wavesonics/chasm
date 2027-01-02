package io.github.charlietap.chasm.native.benchmark

import com.github.michaelbull.result.getOrThrow
import io.github.charlietap.chasm.compiler.frontend.ModuleCompiler
import io.github.charlietap.chasm.config.CpuLimits
import io.github.charlietap.chasm.config.Limits
import io.github.charlietap.chasm.config.RuntimeConfig
import io.github.charlietap.chasm.config.fuel
import io.github.charlietap.chasm.embedding.dsl.imports
import io.github.charlietap.chasm.embedding.function
import io.github.charlietap.chasm.embedding.module
import io.github.charlietap.chasm.embedding.shapes.DecodedModule
import io.github.charlietap.chasm.embedding.shapes.Import
import io.github.charlietap.chasm.embedding.shapes.Instance
import io.github.charlietap.chasm.embedding.shapes.Module
import io.github.charlietap.chasm.embedding.shapes.Store
import io.github.charlietap.chasm.embedding.shapes._payload
import io.github.charlietap.chasm.embedding.shapes.expect
import io.github.charlietap.chasm.embedding.store
import io.github.charlietap.chasm.embedding.value.NumberValue
import io.github.charlietap.chasm.host.writeI64
import io.github.charlietap.chasm.native.NativeCompilation
import io.github.charlietap.chasm.native.compile
import kotlinx.coroutines.runBlocking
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

/** The settings Hammer runs plugins with. */
internal val HAMMER_CONFIG = RuntimeConfig(interrupts = true, limits = Limits(cpu = CpuLimits.Metered(Long.MAX_VALUE.fuel)))

/**
 * `gap <module>` says what stops a module compiling; `coremark <module>` scores it interpreted and compiled; `harper` times
 * Harper; `plugins <cases>` times plugins and compares what they output.
 */
fun main(args: Array<String>) = runBlocking {
    when (args.firstOrNull()) {
        "gap" -> gap(read(args[1]))
        "coremark" -> coremark(read(args[1]))
        "harper" -> harper(read(args[1]), args[2].toInt(), args[3].toInt(), args.getOrNull(4))
        "plugins" -> plugins(args[1], args.getOrNull(2), args.getOrNull(3))
        else -> {
            println("usage: benchmark gap|coremark <module>, harper <module> <paragraphs> <checks> [way], or plugins <cases> [case] [way]")
            exitProcess(2)
        }
    }
}

internal fun read(path: String): ByteArray = SystemFileSystem.source(Path(path)).buffered().use { source -> source.readByteArray() }

/** A way to run a module. The compiled ones fail if the module would fall back. */
internal class Way(
    val name: String,
    private val config: RuntimeConfig,
    private val instantiate: suspend (Store, List<Import>) -> Instance,
) {
    fun store(): Store = store(config)

    suspend fun instance(
        store: Store,
        imports: List<Import>,
    ): Instance = instantiate(store, imports)
}

/** [module] compiled each way and interpreted. */
internal fun ways(module: Module): List<Way> {
    val metered = RuntimeConfig(limits = HAMMER_CONFIG.limits)
    return listOfNotNull(
        compiled("native", module, RuntimeConfig()),
        compiled("native, no registers", module, RuntimeConfig(), allocateRegisters = false),
        compiled("native, metered", module, metered),
        compiled("native, as Hammer", module, HAMMER_CONFIG),
        interpreted(module, RuntimeConfig()),
    )
}

/** [module] compiled, when it can be, and interpreted, both with [config]. */
internal fun ways(
    module: Module,
    config: RuntimeConfig,
): List<Way> = listOfNotNull(compiled("native", module, config), interpreted(module, config))

private fun compiled(
    name: String,
    module: Module,
    config: RuntimeConfig,
    allocateRegisters: Boolean = true,
): Way? {
    val (compilation, elapsed) = measureTimedValue { compile(module, allocateRegisters, config.limits.cpu is CpuLimits.Metered, config.interrupts) }
    if (compilation !is NativeCompilation.Compiled) {
        println("$name: not supported")
        return null
    }
    println("$name: compiled in $elapsed, ${compilation.codeBytes} bytes of code")
    return Way(name, config) { store, imports ->
        nativeInstance(store, module, imports, compilation = compilation) { reasons -> error("fell back: $reasons") }.expect("instantiation failed")
    }
}

private fun interpreted(
    module: Module,
    config: RuntimeConfig,
) = Way("interpreter", config) { store, imports -> interpretedInstance(store, module, imports).expect("instantiation failed") }

private suspend fun gap(bytes: ByteArray) {
    val (module, decoding) = measureTimedValue { module(bytes).expect("module did not decode") }
    val (compilation, compiling) = measureTimedValue { compile(module) }
    val frontEnd = measureTime { ModuleCompiler((module._payload() as DecodedModule).module).getOrThrow { failure -> IllegalStateException(failure.toString()) } }
    println("decoded in $decoding, compiled in $compiling, about $frontEnd of it in the front end")
    when (compilation) {
        is NativeCompilation.Compiled -> println("supported: ${compilation.codeBytes} bytes of code")
        is NativeCompilation.Unsupported -> {
            println("${compilation.functions} functions use something unsupported")
            compilation.reasons.entries.sortedByDescending { it.value }.forEach { (reason, count) -> println("$count\t$reason") }
        }
    }
}

private suspend fun coremark(bytes: ByteArray) {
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
        val score = function(way.instance(store, imports), "run")().expect("run failed").first() as NumberValue.F32
        println("${way.name}: CoreMark ${score.value}")
    }
}
