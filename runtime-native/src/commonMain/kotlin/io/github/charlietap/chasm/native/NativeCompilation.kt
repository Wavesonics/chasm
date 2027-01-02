package io.github.charlietap.chasm.native

import com.github.michaelbull.result.getOrElse
import io.github.charlietap.chasm.compiler.backend.native.LoweringOptions
import io.github.charlietap.chasm.compiler.backend.native.ModuleLowerer
import io.github.charlietap.chasm.compiler.backend.native.NativeCode
import io.github.charlietap.chasm.compiler.backend.native.NativeCodeIdentity
import io.github.charlietap.chasm.compiler.backend.native.NativeLowering
import io.github.charlietap.chasm.compiler.backend.native.NativeTarget
import io.github.charlietap.chasm.compiler.backend.native.ParallelModuleLowerer
import io.github.charlietap.chasm.compiler.backend.native.decodeNativeCode
import io.github.charlietap.chasm.compiler.backend.native.encodeNativeCode
import io.github.charlietap.chasm.compiler.frontend.ModuleCompiler
import io.github.charlietap.chasm.compiler.frontend.ParallelModuleCompiler
import io.github.charlietap.chasm.config.CpuLimits
import io.github.charlietap.chasm.config.RuntimeConfig
import io.github.charlietap.chasm.embedding.shapes.DecodedModule
import io.github.charlietap.chasm.embedding.shapes.Module
import io.github.charlietap.chasm.embedding.shapes._payload
import io.github.charlietap.chasm.ast.module.Module as DecodedAst

sealed interface NativeCompilation {

    /** Machine code that any number of instances, in any store, can share. */
    class Compiled internal constructor(
        internal val code: NativeCode,
        internal val target: NativeTarget,
        internal val options: LoweringOptions,
        internal val memory: ExecutableMemory,
    ) : NativeCompilation {
        val meterFuel: Boolean get() = options.meterFuel
        val interruptible: Boolean get() = options.interruptible
        val traceable: Boolean get() = options.traceable
        val codeBytes: Int get() = code.bytes.size

        /**
         * The code in a form that [loadCompilation] takes back, for a host to keep. Only someone who may choose what the
         * host runs should be able to change it. [moduleKey] is what the module is known by, such as a hash of its bytes.
         */
        fun save(moduleKey: ByteArray): ByteArray = encodeNativeCode(code, NativeCodeIdentity(target, options, moduleKey))
    }

    class Unsupported(
        /** What the backend cannot compile, and how many times each occurs, or what is wrong with this machine. */
        val reasons: Map<String, Int>,
        val functions: Int,
    ) : NativeCompilation
}

/**
 * Compiles every function of [module] to machine code, or none of them. The code runs only in stores that meter fuel and
 * allow interrupts as [meterFuel] and [interruptible] say. A trap report names every function that was running only if
 * the code is [traceable], which makes it larger.
 *
 * Nothing is compiled if the environment variable `CHASM_NATIVE` or, on the JVM, the system property `chasm.native` is
 * `off`.
 */
fun compile(
    module: Module,
    allocateRegisters: Boolean = true,
    meterFuel: Boolean = false,
    interruptible: Boolean = false,
    traceable: Boolean = false,
): NativeCompilation {
    unavailable()?.let { reason -> return reason }
    val options = LoweringOptions(allocateRegisters, meterFuel, interruptible, traceable)
    val target = currentTarget()
    val ast = module.decoded()
    val code = ModuleCompiler(ast).getOrElse { failure -> return unsupported(failure.toString()) }
    return install(ModuleLowerer(ast, code, target, options), target, options)
}

/** Does what [compile] does with several threads, of which the caller's is one. The code is the same. */
suspend fun compileInParallel(
    module: Module,
    allocateRegisters: Boolean = true,
    meterFuel: Boolean = false,
    interruptible: Boolean = false,
    traceable: Boolean = false,
): NativeCompilation = compileInParallel(module.decoded(), LoweringOptions(allocateRegisters, meterFuel, interruptible, traceable))

internal suspend fun compileInParallel(
    module: DecodedAst,
    options: LoweringOptions,
): NativeCompilation {
    unavailable()?.let { reason -> return reason }
    val target = currentTarget()
    val code = ParallelModuleCompiler(module, compileExecutor).getOrElse { failure -> return unsupported(failure.toString()) }
    return install(ParallelModuleLowerer(module, code, target, options, compileExecutor, compileWorkers), target, options)
}

/** What code has to do for stores with this configuration. */
internal fun RuntimeConfig.loweringOptions(allocateRegisters: Boolean = true) = LoweringOptions(
    allocateRegisters = allocateRegisters,
    meterFuel = limits.cpu is CpuLimits.Metered,
    interruptible = interrupts,
    traceable = stacktraces,
)

/**
 * What [NativeCompilation.Compiled.save] saved, ready to run, or null if it has to be compiled again: it is damaged, another
 * version of the compiler or another kind of machine made it, or it was compiled from another module or with other options.
 */
fun loadCompilation(
    saved: ByteArray,
    moduleKey: ByteArray,
    allocateRegisters: Boolean = true,
    meterFuel: Boolean = false,
    interruptible: Boolean = false,
    traceable: Boolean = false,
): NativeCompilation.Compiled? {
    if (obstacle() != null) return null
    val options = LoweringOptions(allocateRegisters, meterFuel, interruptible, traceable)
    val target = currentTarget()
    val code = decodeNativeCode(saved, NativeCodeIdentity(target, options, moduleKey)) ?: return null
    return install(NativeLowering.Lowered(code), target, options) as? NativeCompilation.Compiled
}

private fun currentTarget(): NativeTarget = conventionBridge?.target ?: checkNotNull(hostTarget)

private fun unavailable(): NativeCompilation.Unsupported? = obstacle()?.let(::unsupported)

private fun unsupported(reason: String) = NativeCompilation.Unsupported(mapOf(reason to 1), functions = 0)

private fun install(
    lowering: NativeLowering,
    target: NativeTarget,
    options: LoweringOptions,
): NativeCompilation = when (lowering) {
    is NativeLowering.Lowered -> try {
        NativeCompilation.Compiled(lowering.code, target, options, ExecutableMemory(lowering.code.bytes))
    } catch (failure: IllegalStateException) {
        unsupported(failure.message.orEmpty())
    }
    is NativeLowering.Unsupported -> NativeCompilation.Unsupported(lowering.reasons, lowering.functions)
}

private fun Module.decoded() = requireNotNull(_payload() as? DecodedModule) { "only modules decoded by module() can be compiled" }.module
