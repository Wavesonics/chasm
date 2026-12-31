package io.github.charlietap.chasm.native

import com.github.michaelbull.result.get
import io.github.charlietap.chasm.ast.module.toInt
import io.github.charlietap.chasm.compiler.frontend.DefinedFunctionCompiler
import io.github.charlietap.chasm.compiler.frontend.diagnostic.trapSiteTable
import io.github.charlietap.chasm.decoder.WasmFunctionBodyOffsets
import io.github.charlietap.chasm.decoder.WasmModuleDecoder
import io.github.charlietap.chasm.embedding.diagnostic.CompiledTrapSource
import io.github.charlietap.chasm.embedding.diagnostic.ModuleFrames
import io.github.charlietap.chasm.embedding.diagnostic.TrapSource
import io.github.charlietap.chasm.embedding.shapes.Module
import io.github.charlietap.chasm.embedding.shapes._binary
import io.github.charlietap.chasm.embedding.shapes._config
import io.github.charlietap.chasm.embedding.shapes._declarations
import io.github.charlietap.chasm.module.moduleNames
import io.github.charlietap.chasm.runtime.diagnostic.CompiledFrames
import io.github.charlietap.chasm.runtime.diagnostic.CompiledTrace
import io.github.charlietap.chasm.runtime.diagnostic.FunctionTrapSites
import io.github.charlietap.chasm.runtime.diagnostic.TrapSnapshot
import io.github.charlietap.chasm.runtime.exception.InvocationException
import io.github.charlietap.chasm.runtime.instance.FunctionInstance
import io.github.charlietap.chasm.runtime.instance.ModuleInstance
import io.github.charlietap.chasm.runtime.store.Store

/** Generated frames are in no platform stack trace, so the exception itself carries them. */
internal object NativeFrames : CompiledFrames {

    override fun function(
        className: String,
        methodName: String,
    ): Int = CompiledFrames.NOT_COMPILED

    override fun chunk(methodName: String): Boolean = false

    override fun position(
        function: Int,
        className: String,
        methodName: String,
        line: Int,
    ): Int = -1

    override fun trace(
        store: Store,
        exception: Throwable,
    ): CompiledTrace = NativeTrace(exception as? InvocationException)
}

private class NativeTrace(
    private val exception: InvocationException?,
) : CompiledTrace {
    private var next = 0

    override fun segment(
        function: FunctionInstance.WasmFunction,
        frame: (address: Int, position: Int) -> Unit,
    ): Boolean {
        if (exception == null) return false
        while (next < exception.compiledFrameCount) {
            val address = exception.compiledFrameAddress(next)
            val position = exception.compiledFramePosition(next)
            next++
            if (address == InvocationException.ENTERED_COMPILED_CODE) return true
            frame(address, position)
        }
        return false
    }
}

/** Finds names and offsets by reading [module]'s binary again, if it was kept, each time there is a trap to report. */
internal class NativeTrapSource(
    override val instance: ModuleInstance,
    private val module: Module,
) : TrapSource {

    override fun frames(
        runtime: Store,
        snapshot: TrapSnapshot,
    ): ModuleFrames {
        val binary = module._binary()
        val config = module._config()
        val named = binary?.let { bytes -> WasmModuleDecoder(config.copy(decodeNameSection = true), bytes).get() }
        val names = named?.let(::moduleNames) ?: module._declarations().names
        val compiler by lazy { DefinedFunctionCompiler(checkNotNull(named)) }

        fun resolve(function: Int): FunctionTrapSites? {
            val defined = named?.functions?.indexOfFirst { candidate -> candidate.idx.toInt() == function } ?: return null
            if (defined < 0) return null
            val provenance = compiler.compile(defined, recordProvenance = true).get()?.provenance ?: return null
            val offsets = WasmFunctionBodyOffsets(config, binary, defined) ?: return null
            val table = trapSiteTable(named.functions[defined].body.instructions, provenance, offsets) ?: return null
            return FunctionTrapSites(IntArray(0), table.offsets, table.memories)
        }

        val sites = HashMap<Int, FunctionTrapSites?>()
        return CompiledTrapSource(instance, { names }) { function -> sites.getOrPut(function) { resolve(function) } }.frames(runtime, snapshot)
    }
}
