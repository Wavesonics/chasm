package io.github.charlietap.chasm.native

import com.github.michaelbull.result.getOrElse
import io.github.charlietap.chasm.ast.module.typeResolver
import io.github.charlietap.chasm.compiler.backend.x64.LoweringOptions
import io.github.charlietap.chasm.compiler.backend.x64.ModuleLowerer
import io.github.charlietap.chasm.compiler.backend.x64.NativeCode
import io.github.charlietap.chasm.compiler.backend.x64.NativeLowering
import io.github.charlietap.chasm.compiler.frontend.ModuleCompiler
import io.github.charlietap.chasm.embedding.shapes.Module
import io.github.charlietap.chasm.embedding.shapes._module

sealed interface NativeCompilation {

    /** Machine code that any number of instances, in any store, can share. */
    class Compiled internal constructor(
        internal val code: NativeCode,
        val meterFuel: Boolean,
        val interruptible: Boolean,
    ) : NativeCompilation {
        internal val memory = ExecutableMemory(code.bytes)

        val codeBytes: Int get() = code.bytes.size
    }

    class Unsupported(
        /** What the backend cannot compile, and how many times each occurs, or what is wrong with this machine. */
        val reasons: Map<String, Int>,
        val functions: Int,
    ) : NativeCompilation
}

/**
 * Compiles every function of [module] to machine code, or none of them. The code runs only in stores that meter fuel and
 * allow interrupts as [meterFuel] and [interruptible] say.
 */
fun compile(
    module: Module,
    allocateRegisters: Boolean = true,
    meterFuel: Boolean = false,
    interruptible: Boolean = false,
): NativeCompilation {
    unsupportedHost?.let { reason -> return NativeCompilation.Unsupported(mapOf(reason to 1), functions = 0) }
    val ast = module._module()
    val code = ModuleCompiler(ast, ast.typeResolver()).getOrElse { failure ->
        return NativeCompilation.Unsupported(mapOf(failure.toString() to 1), functions = 0)
    }
    return when (val lowering = ModuleLowerer(ast, code, LoweringOptions(allocateRegisters, meterFuel, interruptible))) {
        is NativeLowering.Lowered -> NativeCompilation.Compiled(lowering.code, meterFuel, interruptible)
        is NativeLowering.Unsupported -> NativeCompilation.Unsupported(lowering.reasons, lowering.functions)
    }
}
