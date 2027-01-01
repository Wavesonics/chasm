package io.github.charlietap.chasm.compiler.backend.native

/** What saved code must have been generated for, to be of use. */
class NativeCodeIdentity(
    val target: NativeTarget,
    val options: LoweringOptions,
    /** Tells the module apart from every other one the host may save. */
    val moduleKey: ByteArray,
)

/**
 * [code] as bytes that [decodeNativeCode] reads. The checksum at their end finds damage, and not tampering: whoever can
 * write these bytes chooses what the process runs.
 */
fun encodeNativeCode(
    code: NativeCode,
    identity: NativeCodeIdentity,
): ByteArray {
    val writer = Writer(code.bytes.size + ROOM_BESIDES_CODE)
    writer.identity(identity)
    writer.bytes(code.bytes)
    writer.int(code.entry)
    writer.ints(code.functions)
    writer.ints(code.functionTypes)
    writer.int(code.importedGlobals)
    writer.int(code.requests.size)
    for (request in code.requests) {
        writer.int(request.operation.ordinal)
        writer.int(request.first)
        writer.int(request.second)
    }
    writer.boolean(code.holdsReferences)
    writer.boolean(code.usesObjects)
    writer.int(code.minimumParameters)
    writer.boolean(code.traceSites != null)
    code.traceSites?.let { sites -> sites.write(writer) }
    return writer.finish()
}

/** The code in [bytes], or null if they are damaged, or are not from this version of the compiler and for [identity]. */
fun decodeNativeCode(
    bytes: ByteArray,
    identity: NativeCodeIdentity,
): NativeCode? {
    val expected = Writer(ROOM_BESIDES_CODE).apply { identity(identity) }
    if (bytes.size < expected.size + Long.SIZE_BYTES || !expected.isPrefixOf(bytes)) return null
    val end = bytes.size - Long.SIZE_BYTES
    if (checksum(bytes, end) != bytes.longAt(end)) return null
    return try {
        Reader(bytes, expected.size, end).code()
    } catch (_: Malformed) {
        null
    }
}

private fun Writer.identity(identity: NativeCodeIdentity) {
    int(MAGIC)
    int(NativeAbi.VERSION)
    int(identity.target.ordinal)
    boolean(identity.options.allocateRegisters)
    boolean(identity.options.meterFuel)
    boolean(identity.options.interruptible)
    boolean(identity.options.traceable)
    bytes(identity.moduleKey)
}

private fun Reader.code(): NativeCode {
    val bytes = bytes()
    val entry = int()
    val functions = ints()
    val functionTypes = ints()
    val importedGlobals = int()
    val requests = List(count(REQUEST_BYTES)) {
        val operation = HelperOperation.entries.getOrNull(int()) ?: throw Malformed()
        HelperRequest(operation, int(), int())
    }
    val code = NativeCode(
        bytes,
        entry,
        functions,
        functionTypes,
        importedGlobals,
        requests,
        holdsReferences = boolean(),
        usesObjects = boolean(),
        minimumParameters = int(),
        traceSites = if (boolean()) TraceSites.read(this) ?: throw Malformed() else null,
    )
    val offsets = bytes.indices
    if (!isAtEnd || entry !in offsets || functions.any { offset -> offset !in offsets } || functions.size != functionTypes.size) throw Malformed()
    return code
}

private class Malformed : Exception()

internal class Writer(capacity: Int) {
    private var buffer = ByteArray(capacity)

    var size = 0
        private set

    fun int(value: Int) {
        reserve(Int.SIZE_BYTES)
        for (index in 0 until Int.SIZE_BYTES) buffer[size++] = (value ushr (index * Byte.SIZE_BITS)).toByte()
    }

    fun boolean(value: Boolean) = int(if (value) 1 else 0)

    fun bytes(values: ByteArray) {
        int(values.size)
        reserve(values.size)
        values.copyInto(buffer, size)
        size += values.size
    }

    fun ints(values: IntArray) {
        int(values.size)
        values.forEach(::int)
    }

    fun isPrefixOf(bytes: ByteArray): Boolean = bytes.size >= size && (0 until size).all { index -> bytes[index] == buffer[index] }

    fun finish(): ByteArray {
        val sum = checksum(buffer, size)
        int(sum.toInt())
        int((sum ushr Int.SIZE_BITS).toInt())
        return buffer.copyOf(size)
    }

    private fun reserve(count: Int) {
        if (size + count > buffer.size) buffer = buffer.copyOf(maxOf(size + count, buffer.size * 2))
    }
}

internal class Reader(
    private val source: ByteArray,
    private var position: Int,
    private val end: Int,
) {
    val isAtEnd: Boolean get() = position == end

    fun int(): Int {
        if (end - position < Int.SIZE_BYTES) throw Malformed()
        return source.intAt(position).also { position += Int.SIZE_BYTES }
    }

    fun boolean(): Boolean = int() != 0

    /** How many values of [bytes] each follow. */
    fun count(bytes: Int): Int {
        val count = int()
        if (count < 0 || count > (end - position) / bytes) throw Malformed()
        return count
    }

    fun bytes(): ByteArray {
        val count = count(1)
        return source.copyOfRange(position, position + count).also { position += count }
    }

    fun ints(): IntArray = IntArray(count(Int.SIZE_BYTES)) { int() }
}

/** Changes with any one word, and nearly always with more. */
private fun checksum(
    bytes: ByteArray,
    count: Int,
): Long {
    var sum = count.toLong()
    var position = 0
    while (position + Long.SIZE_BYTES <= count) {
        sum = ((sum xor bytes.longAt(position)) * CHECKSUM_FACTOR).rotateLeft(CHECKSUM_ROTATION)
        position += Long.SIZE_BYTES
    }
    while (position < count) sum = ((sum xor bytes[position++].toLong()) * CHECKSUM_FACTOR).rotateLeft(CHECKSUM_ROTATION)
    return sum
}

private fun ByteArray.intAt(position: Int): Int =
    (this[position].toInt() and 0xFF) or
        ((this[position + 1].toInt() and 0xFF) shl 8) or
        ((this[position + 2].toInt() and 0xFF) shl 16) or
        (this[position + 3].toInt() shl 24)

private fun ByteArray.longAt(position: Int): Long =
    (intAt(position).toLong() and 0xFFFF_FFFFL) or (intAt(position + Int.SIZE_BYTES).toLong() shl Int.SIZE_BITS)

private const val MAGIC = 0x434E4843
private const val REQUEST_BYTES = 3 * Int.SIZE_BYTES
private const val ROOM_BESIDES_CODE = 4096
private const val CHECKSUM_FACTOR = -7046029254386353131L
private const val CHECKSUM_ROTATION = 31
