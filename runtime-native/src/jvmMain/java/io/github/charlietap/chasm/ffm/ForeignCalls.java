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
