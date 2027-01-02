package io.github.charlietap.chasm.embedding.internal

internal fun interpreterEngine(
    storeRuntime: StoreRuntime,
    interpreted: ModuleCode,
    code: (interpreted: ModuleCode) -> ModuleCode,
): InterpreterEngine {

    val heap = storeRuntime.store.heap
    val binding = EngineBinding()
    val heldReferences = HeldReferenceTable(binding)
    val codec = InterpreterReferenceCodec(binding, storeRuntime, heldReferences, heap)
    val handles = InterpreterHandles(binding, storeRuntime)
    val allocator = EmbeddingAllocator(storeRuntime)
    val resources = InterpreterHostResources(binding, handles)

    val engine = InterpreterEngine(
        storeRuntime = storeRuntime,
        interpreted = interpreted,
        code = code,
        binding = binding,
        heap = heap,
        heldReferences = heldReferences,
        codec = codec,
        handles = handles,
        values = BoxedValues(),
        hostCalls = InterpreterHostCallAdapters(codec, ReferenceLanes(), resources),
        globals = InterpreterGlobals(handles, codec, heap),
        tables = InterpreterTables(handles, codec, heap),
        structs = InterpreterStructs(codec, heldReferences, allocator, heap),
        arrays = InterpreterArrays(codec, heldReferences, allocator, heap),
        exceptions = InterpreterExceptions(handles, codec, heldReferences, allocator, heap, storeRuntime.store.types.table),
    )
    binding.bind(engine)
    heap.heldRoots = heldReferences

    return engine
}
