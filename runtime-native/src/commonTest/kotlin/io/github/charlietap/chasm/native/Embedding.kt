package io.github.charlietap.chasm.native

import com.github.michaelbull.result.Result
import io.github.charlietap.chasm.config.RuntimeConfig
import io.github.charlietap.chasm.embedding.error.ExecutionError
import io.github.charlietap.chasm.embedding.error.InstantiationError
import io.github.charlietap.chasm.embedding.function
import io.github.charlietap.chasm.embedding.internal.ModuleCode
import io.github.charlietap.chasm.embedding.internal.instantiate
import io.github.charlietap.chasm.embedding.shapes.ChasmResult
import io.github.charlietap.chasm.embedding.shapes.DecodedModule
import io.github.charlietap.chasm.embedding.shapes.Import
import io.github.charlietap.chasm.embedding.shapes.Instance
import io.github.charlietap.chasm.embedding.shapes.Module
import io.github.charlietap.chasm.embedding.shapes.Store
import io.github.charlietap.chasm.embedding.shapes._payload
import io.github.charlietap.chasm.embedding.shapes.expect
import io.github.charlietap.chasm.embedding.value.ExecutionValue
import io.github.charlietap.chasm.runtime.error.ModuleTrapError
import io.github.charlietap.chasm.runtime.instance.ModuleInstance
import kotlinx.coroutines.runBlocking
import io.github.charlietap.chasm.embedding.instance as embeddingInstance
import io.github.charlietap.chasm.embedding.module as embeddingModule
import io.github.charlietap.chasm.runtime.instance.Import as RuntimeImport
import io.github.charlietap.chasm.runtime.store.Store as RuntimeStore

internal fun decoded(bytes: ByteArray): Module = runBlocking { embeddingModule(bytes) }.expect("the module is not valid")

internal val Module.decoded: DecodedModule
    get() = _payload() as DecodedModule

/** Runs however [store] runs modules. */
internal fun storeInstance(
    store: Store,
    module: Module,
    imports: List<Import>,
): ChasmResult<Instance, InstantiationError> = runBlocking { embeddingInstance(store, module, imports) }

internal fun nativeInstance(
    store: Store,
    module: Module,
    imports: List<Import>,
    compilation: NativeCompilation? = null,
    onFallback: (Map<String, Int>) -> Unit = {},
): ChasmResult<Instance, InstantiationError> = runBlocking { instance(store, module, imports, compilation, onFallback) }

internal fun invoke(
    instance: Instance,
    name: String,
    arguments: List<ExecutionValue> = emptyList(),
): ChasmResult<List<ExecutionValue>, ExecutionError> = function(instance, name)(arguments)

/** What is behind a store, found by instantiating an empty module in it. */
internal fun Store.runtime(): RuntimeStore {
    lateinit var runtime: RuntimeStore
    val code = { interpreted: ModuleCode ->
        object : ModuleCode by interpreted {
            override suspend fun instantiate(
                config: RuntimeConfig,
                store: RuntimeStore,
                module: DecodedModule,
                imports: List<RuntimeImport>,
            ): Result<ModuleInstance, ModuleTrapError> {
                runtime = store
                return interpreted.instantiate(config, store, module, imports)
            }
        }
    }
    runBlocking { instantiate(this@runtime, decoded(EMPTY_MODULE), emptyList(), code) }.expect("the empty module was refused")
    return runtime
}

private val EMPTY_MODULE = byteArrayOf(0, 'a'.code.toByte(), 's'.code.toByte(), 'm'.code.toByte(), 1, 0, 0, 0)
