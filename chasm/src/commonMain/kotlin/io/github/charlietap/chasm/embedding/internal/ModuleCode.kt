package io.github.charlietap.chasm.embedding.internal

import com.github.michaelbull.result.Result
import io.github.charlietap.chasm.InternalChasmApi
import io.github.charlietap.chasm.config.RuntimeConfig
import io.github.charlietap.chasm.embedding.diagnostic.TrapSource
import io.github.charlietap.chasm.embedding.error.ExecutionError
import io.github.charlietap.chasm.embedding.error.InstantiationError
import io.github.charlietap.chasm.embedding.shapes.ChasmResult
import io.github.charlietap.chasm.embedding.shapes.DecodedModule
import io.github.charlietap.chasm.embedding.shapes.Import
import io.github.charlietap.chasm.embedding.shapes.Instance
import io.github.charlietap.chasm.embedding.shapes.Module
import io.github.charlietap.chasm.embedding.shapes.Store
import io.github.charlietap.chasm.embedding.shapes._engine
import io.github.charlietap.chasm.executor.instantiator.ParallelModuleInstantiator
import io.github.charlietap.chasm.parallel.ParallelTaskExecutor
import io.github.charlietap.chasm.runtime.error.ModuleTrapError
import io.github.charlietap.chasm.runtime.instance.ModuleInstance
import io.github.charlietap.chasm.runtime.instance.Import as RuntimeImport
import io.github.charlietap.chasm.runtime.store.Store as RuntimeStore

/** Where the functions of a module instantiated in an interpreter's store come from. */
@InternalChasmApi
interface ModuleCode {

    suspend fun instantiate(
        config: RuntimeConfig,
        store: RuntimeStore,
        module: DecodedModule,
        imports: List<RuntimeImport>,
    ): Result<ModuleInstance, ModuleTrapError>

    fun trapSource(
        module: DecodedModule,
        instance: ModuleInstance,
    ): TrapSource?
}

/** Instantiates [module] with the code that [code] gives, which can fall back on the interpreted code it gets. */
@InternalChasmApi
suspend fun instantiate(
    store: Store,
    module: Module,
    imports: List<Import>,
    code: (interpreted: ModuleCode) -> ModuleCode,
): ChasmResult<Instance, InstantiationError> {

    val engine = store._engine() as? InterpreterEngine
        ?: return ChasmResult.Error(ExecutionError.Unsupported("the store is not an interpreter's"))

    return engine.instance(module, imports, code)
}

internal class InterpretedCode(
    private val taskExecutor: ParallelTaskExecutor,
    private val trapSources: TrapSources,
) : ModuleCode {

    override suspend fun instantiate(
        config: RuntimeConfig,
        store: RuntimeStore,
        module: DecodedModule,
        imports: List<RuntimeImport>,
    ): Result<ModuleInstance, ModuleTrapError> {
        return ParallelModuleInstantiator(
            config = config,
            store = store,
            module = module.declarations,
            imports = imports,
            taskExecutor = taskExecutor,
            codeInstaller = ParallelModuleCodeInstaller(module.module),
        )
    }

    override fun trapSource(
        module: DecodedModule,
        instance: ModuleInstance,
    ): TrapSource? {
        return trapSources.trapSource(module, instance)
    }
}
