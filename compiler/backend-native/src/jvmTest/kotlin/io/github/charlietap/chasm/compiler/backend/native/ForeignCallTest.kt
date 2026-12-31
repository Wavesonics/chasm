package io.github.charlietap.chasm.compiler.backend.native

import com.github.michaelbull.result.getOrThrow
import io.github.charlietap.chasm.ast.module.typeResolver
import io.github.charlietap.chasm.compiler.frontend.ModuleCompiler
import io.github.charlietap.chasm.config.ModuleConfig
import io.github.charlietap.chasm.decoder.WasmModuleDecoder
import io.github.charlietap.chasm.validator.WasmModuleValidator
import org.junit.Assume.assumeTrue
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_BYTE
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import kotlin.test.Test
import kotlin.test.assertEquals

/** Runs the same bytes a Kotlin/Native host would from a JVM one, through the foreign function API that native images also have. */
class ForeignCallTest {

    private val linker = Linker.nativeLinker()

    private fun function(
        name: String,
        type: FunctionDescriptor,
    ) = linker.downcallHandle(linker.defaultLookup().find(name).orElseThrow(), type)

    @Test
    fun `the JVM can map the code and call it both ways`() {
        assumeTrue(System.getProperty("os.name") == "Linux" && System.getProperty("os.arch") == "amd64")
        val lowered = ModuleLowerer(module(), ModuleCompiler(module(), module().typeResolver()).getOrThrow { error(it.toString()) }, NativeTarget.X64_SYSTEM_V)
        val code = (lowered as NativeLowering.Lowered).code
        Arena.ofConfined().use { arena ->
            val mapped = mapExecutable(code.bytes)
            val memory = arena.allocate(PAGE, WORD)
            val context = arena.allocate(JAVA_LONG, NativeAbi.GLOBALS.toLong())
            context.setAtIndex(JAVA_LONG, NativeAbi.MEMORY_BASE.toLong(), memory.address())
            context.setAtIndex(JAVA_LONG, NativeAbi.MEMORY_BYTES.toLong(), PAGE)
            context.setAtIndex(JAVA_LONG, NativeAbi.HELPER.toLong(), helper(arena).address())
            context.setAtIndex(JAVA_LONG, NativeAbi.STACK_END.toLong(), -1L)
            val enter = linker.downcallHandle(
                mapped.asSlice(code.entry.toLong()),
                FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, JAVA_LONG, JAVA_LONG),
            )
            val values = arena.allocate(JAVA_LONG, 2)

            fun run(
                function: Int,
                vararg arguments: Long,
            ): Int {
                context.setAtIndex(JAVA_LONG, NativeAbi.STACK_BUDGET.toLong(), STACK_BYTES)
                arguments.forEachIndexed { index, argument -> values.setAtIndex(JAVA_LONG, index.toLong(), argument) }
                return enter.invokeWithArguments(context, mapped.asSlice(code.functions[function].toLong()), values, arguments.size.toLong(), 1L) as Int
            }

            assertEquals(NativeAbi.OK, run(FIB, 20))
            assertEquals(6765, values.getAtIndex(JAVA_LONG, 0).toInt())

            assertEquals(NativeAbi.OK, run(STORE_AND_LOAD, PAGE - WORD, Long.MIN_VALUE))
            assertEquals(Long.MIN_VALUE, values.getAtIndex(JAVA_LONG, 0))
            assertEquals(NativeAbi.MEMORY_OUT_OF_BOUNDS, run(STORE_AND_LOAD, PAGE - WORD + 1, 0))

            assertEquals(NativeAbi.OK, run(CALL_TWICE, 21))
            assertEquals(43, values.getAtIndex(JAVA_LONG, 0).toInt())

            context.setAtIndex(JAVA_LONG, NativeAbi.STACK_END.toLong(), 1L)
            assertEquals(NativeAbi.WRONG_STACK, run(CALL_TWICE, 21))
            assertEquals(21, values.getAtIndex(JAVA_LONG, 0).toInt())
        }
    }

    private fun mapExecutable(bytes: ByteArray): MemorySegment {
        val mmap = function("mmap", FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_LONG, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_LONG))
        val mprotect = function("mprotect", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_LONG, JAVA_INT))
        val size = bytes.size.toLong()
        val mapped = (mmap.invokeWithArguments(MemorySegment.NULL, size, READ or WRITE, PRIVATE or ANONYMOUS, -1, 0L) as MemorySegment)
            .reinterpret(size)
        MemorySegment.copy(bytes, 0, mapped, JAVA_BYTE, 0, bytes.size)
        assertEquals(0, mprotect.invokeWithArguments(mapped, size, READ or EXECUTE))
        return mapped
    }

    private fun helper(arena: Arena): MemorySegment = linker.upcallStub(
        MethodHandles.lookup().findStatic(
            ForeignCallTest::class.java,
            "twice",
            MethodType.methodType(Int::class.java, MemorySegment::class.java, Int::class.java, MemorySegment::class.java),
        ),
        FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS),
        arena,
    )

    private fun module() = ModuleConfig().let { config ->
        val bytes = checkNotNull(javaClass.classLoader.getResourceAsStream("kernels.wasm")).use { stream -> stream.readBytes() }
        val module = WasmModuleDecoder(config, bytes).getOrThrow { error(it.toString()) }
        WasmModuleValidator(config, module).getOrThrow { error(it.toString()) }
    }

    companion object {
        private const val FIB = 0
        private const val STORE_AND_LOAD = 1
        private const val CALL_TWICE = 2

        private const val PAGE = 65536L
        private const val WORD = 8L
        private const val STACK_BYTES = 256L * 1024

        private const val READ = 1
        private const val WRITE = 2
        private const val EXECUTE = 4
        private const val PRIVATE = 2
        private const val ANONYMOUS = 0x20

        @JvmStatic
        @Suppress("unused")
        fun twice(
            context: MemorySegment,
            operation: Int,
            values: MemorySegment,
        ): Int {
            check(operation == 0) { "unexpected operation $operation on $context" }
            val word = values.reinterpret(WORD)
            word.set(JAVA_LONG, 0, word.get(JAVA_LONG, 0) * 2)
            return NativeAbi.OK
        }
    }
}
