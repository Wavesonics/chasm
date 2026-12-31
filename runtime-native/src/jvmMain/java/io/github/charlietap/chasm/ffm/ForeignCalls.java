package io.github.charlietap.chasm.ffm;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;

import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;
import static java.lang.foreign.ValueLayout.JAVA_LONG_UNALIGNED;

/**
 * Calls to native code. Java because Kotlin cannot give invokeExact a primitive return type. A native image initializes
 * this at build time, without which each call takes microseconds, so it must not hold anything found at run time.
 */
public final class ForeignCalls {
    private static final MethodHandle ENTER = downcall(FunctionDescriptor.of(JAVA_INT, longs(5)));
    private static final MethodHandle MMAP =
        downcall(FunctionDescriptor.of(JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_LONG));
    private static final MethodHandle MPROTECT = downcall(FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_LONG, JAVA_INT));
    private static final MethodHandle TWO_LONGS = downcall(FunctionDescriptor.of(JAVA_INT, longs(2)));
    private static final MethodHandle THREAD_SELF = downcall(FunctionDescriptor.of(JAVA_LONG));
    private static final MethodHandle ONE_LONG = downcall(FunctionDescriptor.of(JAVA_INT, longs(1)));
    private static final MethodHandle THREE_LONGS = downcall(FunctionDescriptor.of(JAVA_INT, longs(3)));
    private static final MethodHandle VIRTUAL_ALLOC =
        downcall(FunctionDescriptor.of(JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_INT, JAVA_INT));
    private static final MethodHandle VIRTUAL_PROTECT =
        downcall(FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_LONG, JAVA_INT, JAVA_LONG));
    private static final MethodHandle LONG_OF_ONE = downcall(FunctionDescriptor.of(JAVA_LONG, longs(1)));
    private static final MethodHandle LONG_OF_THREE = downcall(FunctionDescriptor.of(JAVA_LONG, longs(3)));
    private static final MethodHandle LONG_OF_FOUR = downcall(FunctionDescriptor.of(JAVA_LONG, longs(4)));
    private static final MemorySegment EVERYTHING = MemorySegment.NULL.reinterpret(Long.MAX_VALUE);

    private ForeignCalls() {
    }

    private static MethodHandle downcall(FunctionDescriptor type) {
        return Linker.nativeLinker().downcallHandle(type);
    }

    private static MemoryLayout[] longs(int count) {
        MemoryLayout[] layouts = new MemoryLayout[count];
        java.util.Arrays.fill(layouts, JAVA_LONG);
        return layouts;
    }

    public static int enter(long entry, long context, long code, long values, long parameters, long results) throws Throwable {
        return (int) ENTER.invokeExact(MemorySegment.ofAddress(entry), context, code, values, parameters, results);
    }

    public static long mmap(MemorySegment function, long size, int protection, int flags) throws Throwable {
        return (long) MMAP.invokeExact(function, 0L, size, protection, flags, -1, 0L);
    }

    public static int mprotect(MemorySegment function, long address, long size, int protection) throws Throwable {
        return (int) MPROTECT.invokeExact(function, address, size, protection);
    }

    public static int munmap(MemorySegment function, long address, long size) throws Throwable {
        return (int) TWO_LONGS.invokeExact(function, address, size);
    }

    public static long pthreadSelf(MemorySegment function) throws Throwable {
        return (long) THREAD_SELF.invokeExact(function);
    }

    public static int readAttributes(MemorySegment function, long thread, long attributes) throws Throwable {
        return (int) TWO_LONGS.invokeExact(function, thread, attributes);
    }

    public static int destroyAttributes(MemorySegment function, long attributes) throws Throwable {
        return (int) ONE_LONG.invokeExact(function, attributes);
    }

    public static int attributesStack(MemorySegment function, long attributes, long lowest, long bytes) throws Throwable {
        return (int) THREE_LONGS.invokeExact(function, attributes, lowest, bytes);
    }

    public static long virtualAlloc(MemorySegment function, long address, long size, int type, int protection) throws Throwable {
        return (long) VIRTUAL_ALLOC.invokeExact(function, address, size, type, protection);
    }

    public static int virtualProtect(MemorySegment function, long address, long size, int protection, long previous) throws Throwable {
        return (int) VIRTUAL_PROTECT.invokeExact(function, address, size, protection, previous);
    }

    public static int virtualFree(MemorySegment function, long address, long size, int type) throws Throwable {
        return (int) MPROTECT.invokeExact(function, address, size, type);
    }

    /** The function returns nothing, so what this reads as its result is dropped. */
    public static void stackLimits(MemorySegment function, long lowest, long end) throws Throwable {
        int ignored = (int) TWO_LONGS.invokeExact(function, lowest, end);
    }

    public static long ofThread(MemorySegment function, long thread) throws Throwable {
        return (long) LONG_OF_ONE.invokeExact(function, thread);
    }

    public static long openMemory(MemorySegment function, long address, long size, long mode) throws Throwable {
        return (long) LONG_OF_THREE.invokeExact(function, address, size, mode);
    }

    public static int setBuffer(MemorySegment function, long stream, long buffer, int mode, long size) throws Throwable {
        return (int) VIRTUAL_PROTECT.invokeExact(function, stream, buffer, mode, size);
    }

    public static long write(MemorySegment function, long source, long size, long stream) throws Throwable {
        return (long) LONG_OF_FOUR.invokeExact(function, source, 1L, size, stream);
    }

    public static int callWritingCode(MemorySegment function, MemorySegment callback, long argument) throws Throwable {
        return (int) TWO_LONGS.invokeExact(function, callback.address(), argument);
    }

    public static int close(MemorySegment function, long stream) throws Throwable {
        return (int) ONE_LONG.invokeExact(function, stream);
    }

    /** The function returns nothing, so what this reads as its result is dropped. */
    public static void invalidateInstructions(MemorySegment function, long address, long size) throws Throwable {
        int ignored = (int) TWO_LONGS.invokeExact(function, address, size);
    }

    public static long readWord(long address) {
        return EVERYTHING.get(JAVA_LONG_UNALIGNED, address);
    }

    public static void writeWord(long address, long value) {
        EVERYTHING.set(JAVA_LONG_UNALIGNED, address, value);
    }

    public static void copy(byte[] bytes, long address) {
        MemorySegment.copy(bytes, 0, EVERYTHING, JAVA_BYTE, address, bytes.length);
    }
}
