package io.github.charlietap.chasm.native.fuzz

import kotlin.random.Random

/** The types that values have. A reference to an array or struct names its type, by an index that every module gives it. */
internal enum class Kind(
    vararg val code: Int,
) {
    I32(0x7F),
    I64(0x7E),
    F32(0x7D),
    F64(0x7C),
    ANY(0x6E),
    BYTES(NULLABLE, 0),
    SHORTS(NULLABLE, 1),
    WORDS(NULLABLE, 2),
    REFERENCES(NULLABLE, 3),
    NODE(NULLABLE, 4),

    /** A subtype of [NODE]. */
    WIDE(NULLABLE, 5),
    EXCEPTION(0x69),
    ;

    val isReference: Boolean get() = this > F64

    /** The heap type, or the type's index. */
    val heap: Int get() = code.last()
}

private const val NULLABLE = 0x63
private val NUMBERS = listOf(Kind.I32, Kind.I64, Kind.F32, Kind.F64)
private val ARRAYS = listOf(Kind.BYTES, Kind.SHORTS, Kind.WORDS, Kind.REFERENCES)
private val STRUCTS = listOf(Kind.NODE, Kind.WIDE)
private val COMPOSITES = ARRAYS + STRUCTS

/** What a field or element is on the stack, and in the object if that is narrower. */
private class Field(
    val kind: Kind,
    val packed: Int? = null,
)

private fun fields(kind: Kind): List<Field> = when (kind) {
    Kind.BYTES -> listOf(Field(Kind.I32, 0x78))
    Kind.SHORTS -> listOf(Field(Kind.I32, 0x77))
    Kind.WORDS -> listOf(Field(Kind.I64))
    Kind.REFERENCES -> listOf(Field(Kind.ANY))
    Kind.NODE -> listOf(Field(Kind.I32), Field(Kind.NODE), Field(Kind.I64), Field(Kind.I32, 0x78), Field(Kind.F64), Field(Kind.ANY))
    Kind.WIDE -> fields(Kind.NODE) + listOf(Field(Kind.F32), Field(Kind.I32, 0x77), Field(Kind.REFERENCES))
    else -> emptyList()
}

internal class Signature(
    val parameters: List<Kind>,
    val results: List<Kind>,
)

/** A valid module whose exports are its functions `f0`, `f1` and so on, its `memory`, and those of its globals `g0`, `g1` and so on that [globals] has. */
internal class GeneratedModule(
    val bytes: ByteArray,
    val functions: List<Signature>,
    val globals: List<Int>,
    val usesObjects: Boolean,
)

private class Bytes {
    private var content = ByteArray(256)
    var size = 0
        private set

    fun byte(value: Int) {
        if (size == content.size) content = content.copyOf(size * 2)
        content[size++] = value.toByte()
    }

    fun bytes(vararg values: Int) = values.forEach(::byte)

    fun unsigned(value: Int) {
        var rest = value
        while (rest ushr 7 != 0) {
            byte(rest and 0x7F or 0x80)
            rest = rest ushr 7
        }
        byte(rest)
    }

    fun signed(value: Long) {
        var rest = value
        while (rest !in -64L..63L) {
            byte((rest and 0x7F).toInt() or 0x80)
            rest = rest shr 7
        }
        byte((rest and 0x7F).toInt())
    }

    fun fixed(
        value: Long,
        count: Int,
    ) = repeat(count) { index -> byte((value ushr (index * 8)).toInt()) }

    fun kind(kind: Kind) = kind.code.forEach(::byte)

    fun name(value: String) = nested { value.encodeToByteArray().forEach { byte(it.toInt()) } }

    fun nested(write: Bytes.() -> Unit) {
        val inner = Bytes().apply(write)
        unsigned(inner.size)
        append(inner)
    }

    fun append(other: Bytes) = repeat(other.size) { index -> byte(other.content[index].toInt()) }

    fun section(
        id: Int,
        write: Bytes.() -> Unit,
    ) {
        byte(id)
        nested(write)
    }

    fun toByteArray() = content.copyOf(size)
}

/**
 * Makes the module that [seed] stands for. Every float operation that may make a NaN replaces it with one particular NaN,
 * because Wasm leaves its bits open. Nothing else in a module is open to choice except how deep calls can go.
 */
internal fun generateModule(seed: Long): GeneratedModule = ModuleGenerator(Random(seed)).generate()

private class ModuleGenerator(
    private val random: Random,
) {
    private val usesObjects = random.nextBoolean()
    private val types = ArrayList<Signature>()
    private val globals = List(random.nextInt(1, 7)) { kind() }
    private val exportedGlobals = globals.indices.filter { !chance(3) }
    private val functions = List(random.nextInt(2, 8)) { signature() }
    private val initialPages = random.nextInt(1, 3)
    private val tableSize = random.nextInt(1, 12)
    private val hostSignature = Signature(listOf(Kind.I32), listOf(Kind.I32))
    private val hostType = type(hostSignature)
    private val functionTypes = functions.map(::type)
    private val tags = if (usesObjects) List(random.nextInt(1, 4)) { kinds(3) } else emptyList()
    private val tagTypes = tags.map { parameters -> type(Signature(parameters, emptyList())) }

    private fun kind() = if (usesObjects && chance(3)) (COMPOSITES + Kind.ANY).random(random) else NUMBERS.random(random)

    private fun kinds(limit: Int) = List(random.nextInt(limit + 1)) { kind() }

    private fun signature() = Signature(kinds(if (random.nextInt(6) == 0) 9 else 4), kinds(if (random.nextInt(4) == 0) 4 else 1))

    private fun type(signature: Signature): Int {
        val known = types.indexOfFirst { type -> type.parameters == signature.parameters && type.results == signature.results }
        if (known >= 0) return COMPOSITES.size + known
        types += signature
        return COMPOSITES.size + types.size - 1
    }

    private fun chance(oneIn: Int) = random.nextInt(oneIn) == 0

    fun generate(): GeneratedModule {
        val bodies = functions.map { signature -> FunctionGenerator(signature).generate() }
        val module = Bytes()
        with(module) {
            bytes(0x00, 0x61, 0x73, 0x6D, 1, 0, 0, 0)
            section(1) {
                unsigned(COMPOSITES.size + types.size)
                COMPOSITES.forEach { composite(it) }
                types.forEach { type ->
                    byte(0x60)
                    unsigned(type.parameters.size)
                    type.parameters.forEach(::kind)
                    unsigned(type.results.size)
                    type.results.forEach(::kind)
                }
            }
            section(2) {
                unsigned(1)
                name("env")
                name("host")
                byte(0)
                unsigned(hostType)
            }
            section(3) {
                unsigned(functions.size)
                functionTypes.forEach(::unsigned)
            }
            section(4) {
                bytes(2, 0x70, 0)
                unsigned(tableSize)
                bytes(Kind.ANY.heap, 1, 8, 12)
            }
            section(5) {
                bytes(1, 1)
                unsigned(initialPages)
                unsigned(initialPages + 2)
            }
            section(13) {
                unsigned(tagTypes.size)
                tagTypes.forEach { type ->
                    byte(0)
                    unsigned(type)
                }
            }
            section(6) {
                unsigned(globals.size)
                globals.forEach { kind ->
                    kind(kind)
                    byte(1)
                    constant(kind)
                    byte(END)
                }
            }
            section(7) {
                unsigned(functions.size + exportedGlobals.size + 1)
                functions.indices.forEach { index ->
                    name("f$index")
                    byte(0)
                    unsigned(index + 1)
                }
                name("memory")
                bytes(2, 0)
                exportedGlobals.forEach { index ->
                    name("g$index")
                    byte(3)
                    unsigned(index)
                }
            }
            section(9) {
                // The elements after the segment stay null.
                val count = random.nextInt(tableSize + 1)
                bytes(2, 0, I32_CONST, 0, END)
                unsigned(count)
                repeat(count) { unsigned(random.nextInt(functions.size + 1)) }
                bytes(5, Kind.ANY.heap, PASSIVE_ELEMENTS)
                repeat(PASSIVE_ELEMENTS) {
                    constant(Kind.ANY)
                    byte(END)
                }
            }
            section(12) { unsigned(2) }
            section(10) {
                unsigned(bodies.size)
                bodies.forEach { body ->
                    unsigned(body.size)
                    append(body)
                }
            }
            section(11) {
                bytes(2, 0, I32_CONST)
                signed(random.nextInt(1000).toLong())
                byte(END)
                nested { repeat(random.nextInt(200)) { byte(random.nextInt()) } }
                byte(1)
                nested { repeat(PASSIVE_BYTES) { byte(random.nextInt()) } }
            }
        }
        return GeneratedModule(module.toByteArray(), functions, exportedGlobals, usesObjects)
    }

    private fun Bytes.composite(kind: Kind) {
        when (kind) {
            Kind.NODE -> bytes(0x50, 0, 0x5F)
            Kind.WIDE -> bytes(0x4F, 1, Kind.NODE.heap, 0x5F)
            else -> byte(0x5E)
        }
        val fields = fields(kind)
        if (kind in STRUCTS) unsigned(fields.size)
        fields.forEach { field ->
            if (field.packed == null) kind(field.kind) else byte(field.packed)
            byte(1)
        }
    }

    private fun Bytes.nothing(kind: Kind) = bytes(REF_NULL, kind.heap)

    /** A constant expression. */
    private fun Bytes.constant(kind: Kind) {
        when (kind) {
            Kind.I32 -> {
                byte(I32_CONST)
                signed(integer().toInt().toLong())
            }
            Kind.I64 -> {
                byte(0x42)
                signed(integer())
            }
            Kind.F32 -> {
                byte(0x43)
                fixed(float().toFloat().toRawBits().toLong(), 4)
            }
            Kind.F64 -> {
                byte(0x44)
                fixed(float().toRawBits(), 8)
            }
            Kind.ANY -> if (chance(3)) {
                constant(COMPOSITES.random(random))
            } else {
                constant(Kind.I32)
                bytes(GC, 0x1C)
            }
            Kind.NODE, Kind.WIDE -> bytes(GC, 0x01, kind.heap)
            Kind.EXCEPTION -> nothing(kind)
            else -> {
                byte(I32_CONST)
                signed(random.nextInt(8, 20).toLong())
                bytes(GC, 0x07, kind.heap)
            }
        }
    }

    private fun integer(): Long = when (random.nextInt(4)) {
        0 -> random.nextInt(-4, 70).toLong()
        1 -> (1L shl random.nextInt(64)) + random.nextInt(-1, 2)
        2 -> random.nextInt().toLong()
        else -> random.nextLong()
    }

    private fun float(): Double = when (random.nextInt(5)) {
        0 -> FLOATS[random.nextInt(FLOATS.size)]
        1 -> integer().toDouble()
        2 -> integer().toDouble() + 0.5
        3 -> random.nextDouble(-10.0, 10.0)
        else -> Double.fromBits(random.nextLong()).let { value -> if (value.isNaN()) Double.NaN else value }
    }

    /** Operands are pushed by recursion, which [budget] bounds. */
    private inner class FunctionGenerator(
        private val signature: Signature,
    ) {
        private val code = Bytes()
        private val locals = signature.parameters + List(random.nextInt(if (chance(4)) 14 else 5)) { kind() }

        // The branch operands of each enclosing block, outermost first.
        private val labels = arrayListOf(signature.results)
        private var budget = random.nextInt(10, 160)

        // One more local of each kind, which only the generator's own sequences use.
        private fun scratch(kind: Kind) = locals.size + kind.ordinal

        fun generate(): Bytes {
            repeat(random.nextInt(1, 7)) { statement() }
            signature.results.forEach(::expression)
            code.byte(END)
            val body = Bytes()
            val own = locals.drop(signature.parameters.size) + if (usesObjects) Kind.entries else NUMBERS
            body.unsigned(own.size)
            own.forEach { kind ->
                body.unsigned(1)
                body.kind(kind)
            }
            body.append(code)
            return body
        }

        private fun local(kind: Kind): Int? = locals.indices.filter { index -> locals[index] == kind }.randomOrNull(random)

        private fun op(
            opcode: Int,
            index: Int,
        ) {
            code.byte(opcode)
            code.unsigned(index)
        }

        private fun spend(): Boolean {
            budget--
            return budget > 0
        }

        private fun body(
            results: List<Kind>,
            label: List<Kind>,
            mayLeave: Boolean = false,
        ) {
            labels.add(label)
            repeat(random.nextInt(3)) { statement() }
            results.forEach(::expression)
            if (mayLeave && chance(2)) leave()
            labels.removeLast()
        }

        private fun blockType(results: List<Kind>) = when (results.size) {
            0 -> code.byte(0x40)
            1 -> code.kind(results[0])
            else -> code.signed(type(Signature(emptyList(), results)).toLong())
        }

        private fun statement() {
            if (!spend()) return
            if (usesObjects && chance(3)) return objectStatement()
            when (random.nextInt(20)) {
                0, 1, 2 -> {
                    val index = locals.indices.randomOrNull(random) ?: return
                    expression(locals[index])
                    op(LOCAL_SET, index)
                }
                3, 4 -> {
                    val index = random.nextInt(globals.size)
                    expression(globals[index])
                    op(0x24, index)
                }
                5, 6, 7 -> store()
                8, 9 -> branchy()
                10 -> loop()
                11 -> call(random.nextInt(functions.size + 1), keep = null)
                12 -> bulk()
                13 -> {
                    expression(Kind.I32)
                    code.byte(0x04)
                    blockType(emptyList())
                    body(emptyList(), emptyList(), mayLeave = true)
                    code.byte(END)
                }
                14 -> {
                    code.byte(I32_CONST)
                    code.signed(random.nextInt(3).toLong())
                    code.bytes(0x40, 0, DROP)
                }
                15 -> jumpTable()
                16, 17 -> permute()
                18 -> loopWithParameters()
                else -> {
                    expression(kind())
                    code.byte(DROP)
                }
            }
        }

        /** Leaves the enclosing block, function or module. Whatever follows is never run. */
        private fun leave() {
            when (random.nextInt(7)) {
                0 -> code.byte(0x00)
                5, 6 -> tailCall()
                1 -> {
                    signature.results.forEach(::expression)
                    code.byte(0x0F)
                }
                else -> {
                    val depth = random.nextInt(labels.size)
                    labels[labels.size - 1 - depth].forEach(::expression)
                    op(0x0C, depth)
                }
            }
        }

        private fun branchy() {
            val results = kinds(2)
            code.byte(0x02)
            blockType(results)
            labels.add(results)
            repeat(random.nextInt(1, 3)) {
                statement()
                val depth = random.nextInt(labels.size)
                val operands = labels[labels.size - 1 - depth]
                operands.forEach(::expression)
                expression(Kind.I32)
                op(0x0D, depth)
                operands.forEach { code.byte(DROP) }
            }
            results.forEach(::expression)
            labels.removeLast()
            code.byte(END)
            results.reversed().forEach(::keepOrDrop)
        }

        private fun keepOrDrop(kind: Kind) {
            val index = if (chance(3)) null else local(kind)
            if (index == null) code.byte(DROP) else op(LOCAL_SET, index)
        }

        private fun loop() {
            code.byte(0x03)
            blockType(emptyList())
            labels.add(emptyList())
            repeat(random.nextInt(1, 4)) { statement() }
            // Fuel ends the loops that this does not.
            expression(Kind.I32)
            if (chance(2)) {
                code.bytes(I32_CONST, 7, 0x71)
            }
            op(0x0D, 0)
            labels.removeLast()
            code.byte(END)
        }

        /** Moves values between locals of one type as if all at once. */
        private fun permute() {
            val kind = locals.randomOrNull(random) ?: return
            val candidates = locals.indices.filter { index -> locals[index] == kind }.shuffled(random).take(random.nextInt(2, 6))
            candidates.forEach { index -> op(LOCAL_GET, index) }
            candidates.shuffled(random).forEach { index -> op(LOCAL_SET, index) }
        }

        /** Each iteration takes its operands from the last one's, in another order where their types allow. */
        private fun loopWithParameters() {
            val parameters = List(random.nextInt(1, 5)) { kind() }
            parameters.forEach(::expression)
            code.byte(0x03)
            code.signed(type(Signature(parameters, parameters)).toLong())
            labels.add(parameters)
            val holders = parameters.map { kind -> local(kind) ?: scratch(kind) }
            holders.reversed().forEach { index -> op(LOCAL_SET, index) }
            if (chance(2)) statement()
            holders.indices.forEach { index ->
                val sources = holders.filterIndexed { other, _ -> parameters[other] == parameters[index] }
                if (chance(4)) expression(parameters[index]) else op(LOCAL_GET, sources.random(random))
            }
            expression(Kind.I32)
            code.bytes(I32_CONST, 7, 0x71)
            op(0x0D, 0)
            labels.removeLast()
            code.byte(END)
            parameters.reversed().forEach(::keepOrDrop)
        }

        private fun jumpTable() {
            val count = random.nextInt(1, 5)
            repeat(count) {
                code.byte(0x02)
                blockType(emptyList())
                labels.add(emptyList())
            }
            expression(Kind.I32)
            if (!chance(3)) code.bytes(I32_CONST, 7, 0x71)
            op(0x0E, count)
            repeat(count + 1) { code.unsigned(random.nextInt(count)) }
            repeat(count) {
                labels.removeLast()
                code.byte(END)
                statement()
            }
        }

        private fun address() {
            expression(Kind.I32)
            if (!chance(25)) {
                code.byte(I32_CONST)
                code.signed(0xFFF8L)
                code.byte(0x71)
            }
        }

        private fun memoryArgument() {
            code.unsigned(0)
            code.unsigned(if (chance(40)) random.nextInt() else random.nextInt(8))
        }

        private fun store() {
            val opcode = random.nextInt(0x36, 0x3F)
            val kind = when (opcode) {
                0x36, 0x3A, 0x3B -> Kind.I32
                0x38 -> Kind.F32
                0x39 -> Kind.F64
                else -> Kind.I64
            }
            address()
            expression(kind)
            code.byte(opcode)
            memoryArgument()
        }

        private fun bulk() {
            address()
            if (chance(2)) {
                address()
                length()
                code.bytes(0xFC, 10, 0, 0)
            } else {
                expression(Kind.I32)
                length()
                code.bytes(0xFC, 11, 0)
            }
        }

        private fun length() {
            expression(Kind.I32)
            if (!chance(20)) {
                code.byte(I32_CONST)
                code.signed(0xFF)
                code.byte(0x71)
            }
        }

        /** Calls the function at [index], where 0 is the host's. Leaves the result of type [keep], and no other. */
        private fun call(
            index: Int,
            keep: Kind?,
        ) {
            val callee = if (index == 0) hostSignature else functions[index - 1]
            callee.parameters.forEach(::expression)
            callOperation(index, direct = 0x10, indirect = 0x11, reference = 0x14)
            settle(callee.results, keep)
        }

        private fun callOperation(
            index: Int,
            direct: Int,
            indirect: Int,
            reference: Int,
        ) {
            val type = if (index == 0) hostType else functionTypes[index - 1]
            when {
                chance(5) -> {
                    // Most often an element that is there. The type it finds is another matter.
                    expression(Kind.I32)
                    mask(3, unlessOneIn = 6)
                    op(indirect, type)
                    code.byte(0)
                }
                // Only an exported function can be referred to.
                index > 0 && chance(4) -> {
                    if (chance(20)) op(REF_NULL, type) else op(0xD2, index)
                    op(reference, type)
                }
                else -> op(direct, index)
            }
        }

        private fun tailCall() {
            val candidates = (0..functions.size).filter { index -> signature.results == if (index == 0) hostSignature.results else functions[index - 1].results }
            val index = candidates.randomOrNull(random) ?: return code.byte(0x00)
            (if (index == 0) hostSignature else functions[index - 1]).parameters.forEach(::expression)
            callOperation(index, direct = 0x12, indirect = 0x13, reference = 0x15)
        }

        private fun mask(
            bits: Int,
            unlessOneIn: Int = 20,
        ) {
            if (chance(unlessOneIn)) return
            code.byte(I32_CONST)
            code.signed(bits.toLong())
            code.byte(0x71)
        }

        private fun gc(
            operation: Int,
            vararg immediates: Int,
        ) = code.bytes(GC, operation, *immediates)

        private fun objectStatement() {
            when (random.nextInt(17)) {
                0, 1, 2 -> {
                    val struct = STRUCTS.random(random)
                    val field = fields(struct).indices.random(random)
                    present(struct)
                    expression(fields(struct)[field].kind)
                    gc(0x05, struct.heap, field)
                }
                3, 4 -> {
                    val array = ARRAYS.random(random)
                    present(array)
                    index()
                    expression(fields(array).single().kind)
                    gc(0x0E, array.heap)
                }
                5 -> {
                    val array = ARRAYS.random(random)
                    present(array)
                    index()
                    expression(fields(array).single().kind)
                    index()
                    gc(0x10, array.heap)
                }
                6 -> {
                    val array = ARRAYS.random(random)
                    repeat(2) {
                        present(array)
                        index()
                    }
                    index()
                    gc(0x11, array.heap, array.heap)
                }
                7 -> {
                    val array = ARRAYS.random(random)
                    present(array)
                    repeat(3) { index() }
                    gc(if (array == Kind.REFERENCES) 0x13 else 0x12, array.heap, 1)
                }
                8, 9 -> objectTable()
                10 -> {
                    expression(Kind.I32)
                    mask(tableSize.takeHighestOneBit() - 1)
                    op(0xD2, random.nextInt(functions.size) + 1)
                    code.bytes(0x26, 0)
                }
                11 -> {
                    address()
                    index()
                    index()
                    code.bytes(BULK, 8, 1, 0)
                    if (chance(20)) code.bytes(BULK, 9, 1)
                }
                12 -> perhapsThrow(tags.indices.random(random))
                else -> guarded()
            }
        }

        /** Changes the table of references, whose size is from 8 to 12. */
        private fun objectTable() {
            when (random.nextInt(6)) {
                0, 1 -> {
                    index()
                    expression(Kind.ANY)
                    code.bytes(0x26, 1)
                }
                2 -> {
                    expression(Kind.ANY)
                    code.bytes(I32_CONST, random.nextInt(3), BULK, 15, 1, DROP)
                }
                3 -> {
                    index()
                    expression(Kind.ANY)
                    index()
                    code.bytes(BULK, 17, 1)
                }
                4 -> {
                    repeat(3) { index() }
                    code.bytes(BULK, 14, 1, 1)
                }
                else -> {
                    repeat(3) { index() }
                    code.bytes(BULK, 12, 1, 1)
                    if (chance(20)) code.bytes(BULK, 13, 1)
                }
            }
        }

        /** Catches one tag, and perhaps every other, each to a block of its own. */
        private fun guarded() {
            val tag = tags.indices.random(random)
            val keepsReference = chance(2)
            val inner = if (keepsReference) tags[tag] + Kind.EXCEPTION else tags[tag]
            val catchesAll = chance(2)
            val outer = if (catchesAll && chance(2)) listOf(Kind.EXCEPTION) else emptyList()
            for (results in listOf(outer, inner)) {
                code.byte(0x02)
                blockType(results)
                labels.add(results)
            }
            code.byte(0x1F)
            blockType(emptyList())
            code.bytes(if (catchesAll) 2 else 1, if (keepsReference) 1 else 0, tag, 0)
            if (catchesAll) code.bytes(if (outer.isEmpty()) 2 else 3, 1)
            labels.add(emptyList())
            repeat(random.nextInt(1, 4)) { statement() }
            if (!chance(4)) perhapsThrow(if (chance(4)) tags.indices.random(random) else tag)
            labels.removeLast()
            code.byte(END)
            for (results in listOf(inner, outer)) {
                results.forEach(::expression)
                labels.removeLast()
                code.byte(END)
                results.reversed().forEach { kind -> if (kind == Kind.EXCEPTION) throwAgain() else keepOrDrop(kind) }
            }
        }

        private fun perhapsThrow(tag: Int) {
            expression(Kind.I32)
            code.byte(0x04)
            blockType(emptyList())
            labels.add(emptyList())
            tags[tag].forEach(::expression)
            op(0x08, tag)
            labels.removeLast()
            code.byte(END)
        }

        private fun throwAgain() {
            if (chance(2)) return code.byte(DROP)
            val exception = scratch(Kind.EXCEPTION)
            op(0x22, exception)
            code.bytes(IS_NULL, 0x45, 0x04, 0x40)
            op(LOCAL_GET, exception)
            code.bytes(0x0A, END)
        }

        private fun index() {
            expression(Kind.I32)
            mask(7)
        }

        /** Leaves a reference to a new object in place of a null one, nearly always. */
        private fun present(kind: Kind) {
            when (random.nextInt(12)) {
                0 -> expression(kind)
                1, 2, 3 -> {
                    code.byte(0x02)
                    blockType(listOf(kind))
                    labels.add(listOf(kind))
                    expression(kind)
                    code.bytes(0xD6, 0)
                    code.constant(kind)
                    labels.removeLast()
                    code.byte(END)
                }
                else -> {
                    expression(kind)
                    op(0x22, scratch(kind))
                    code.bytes(IS_NULL, 0x04)
                    blockType(listOf(kind))
                    code.constant(kind)
                    code.byte(0x05)
                    op(LOCAL_GET, scratch(kind))
                    code.byte(END)
                    if (chance(4)) code.byte(0xD4)
                }
            }
        }

        private fun reference(kind: Kind) {
            when (random.nextInt(6)) {
                0 -> if (kind == Kind.ANY) anything() else cast(kind)
                1 -> if (kind == Kind.NODE) {
                    val struct = STRUCTS.random(random)
                    present(struct)
                    gc(0x02, struct.heap, 1)
                } else {
                    create(kind)
                }
                else -> create(kind)
            }
        }

        private fun anything() {
            when (random.nextInt(5)) {
                0 -> {
                    present(Kind.REFERENCES)
                    index()
                    gc(0x0B, Kind.REFERENCES.heap)
                }
                1 -> {
                    present(Kind.NODE)
                    gc(0x02, Kind.NODE.heap, 5)
                }
                2 -> {
                    index()
                    code.bytes(0x25, 1)
                }
                3 -> {
                    expression(Kind.ANY)
                    gc(0x1B)
                    gc(0x1A)
                }
                else -> {
                    expression(Kind.I32)
                    gc(0x1C)
                }
            }
        }

        private fun create(kind: Kind) {
            when (kind) {
                Kind.ANY -> expression(COMPOSITES.random(random))
                Kind.NODE, Kind.WIDE -> if (chance(5)) {
                    code.constant(kind)
                } else {
                    fields(kind).forEach { field -> if (chance(3)) expression(field.kind) else leaf(field.kind) }
                    gc(0x00, kind.heap)
                }
                else -> createArray(kind)
            }
        }

        private fun createArray(kind: Kind) {
            val element = fields(kind).single().kind
            when (random.nextInt(6)) {
                0 -> code.constant(kind)
                1 -> {
                    val length = random.nextInt(12)
                    repeat(length) { leaf(element) }
                    gc(0x08, kind.heap, length)
                }
                2 -> {
                    repeat(2) { index() }
                    gc(if (kind == Kind.REFERENCES) 0x0A else 0x09, kind.heap, 1)
                }
                else -> {
                    expression(element)
                    if (chance(4)) {
                        // An array of 1,024 words or more has a place of its own.
                        code.byte(I32_CONST)
                        code.signed(random.nextInt(1018, 1030).toLong())
                    } else {
                        expression(Kind.I32)
                        mask(if (chance(20)) 0x1FFF else 15, unlessOneIn = Int.MAX_VALUE)
                    }
                    gc(0x06, kind.heap)
                }
            }
        }

        private fun cast(kind: Kind) {
            when (random.nextInt(8)) {
                0 -> {
                    expression(Kind.ANY)
                    gc(if (chance(2)) 0x16 else 0x17, kind.heap)
                }
                1, 2, 3 -> {
                    code.byte(0x02)
                    blockType(listOf(kind))
                    labels.add(listOf(kind))
                    expression(Kind.ANY)
                    gc(0x18, if (chance(2)) 3 else 1, 0, Kind.ANY.heap, kind.heap)
                    code.byte(DROP)
                    code.constant(kind)
                    labels.removeLast()
                    code.byte(END)
                }
                4, 5 -> {
                    code.byte(0x02)
                    blockType(listOf(Kind.ANY))
                    labels.add(listOf(Kind.ANY))
                    expression(Kind.ANY)
                    gc(0x19, if (chance(2)) 3 else 1, 0, Kind.ANY.heap, kind.heap)
                    op(LOCAL_SET, scratch(kind))
                    leaf(Kind.ANY)
                    labels.removeLast()
                    code.bytes(END, DROP)
                    op(LOCAL_GET, scratch(kind))
                }
                else -> {
                    expression(Kind.ANY)
                    op(0x22, scratch(Kind.ANY))
                    gc(if (chance(2)) 0x14 else 0x15, kind.heap)
                    code.byte(0x04)
                    blockType(listOf(kind))
                    op(LOCAL_GET, scratch(Kind.ANY))
                    gc(0x17, kind.heap)
                    code.byte(0x05)
                    code.constant(kind)
                    code.byte(END)
                }
            }
        }

        /** Reads a number of [kind] from an object, or about one. */
        private fun observe(kind: Kind) {
            if (kind == Kind.I32 && chance(2)) return question()
            val (holder, position) = COMPOSITES.flatMap { holder -> fields(holder).indices.map { position -> holder to position } }
                .filter { (holder, position) -> fields(holder)[position].kind == kind }
                .random(random)
            val packed = fields(holder)[position].packed != null
            present(holder)
            if (holder in STRUCTS) {
                gc(
                    if (!packed) {
                        0x02
                    } else if (chance(2)) {
                        0x03
                    } else {
                        0x04
                    },
                    holder.heap,
                    position,
                )
            } else {
                index()
                gc(
                    if (!packed) {
                        0x0B
                    } else if (chance(2)) {
                        0x0C
                    } else {
                        0x0D
                    },
                    holder.heap,
                )
            }
        }

        private fun question() {
            when (random.nextInt(6)) {
                0 -> {
                    expression((COMPOSITES + Kind.ANY).random(random))
                    code.byte(IS_NULL)
                }
                1 -> {
                    repeat(2) { expression(COMPOSITES.random(random)) }
                    code.byte(0xD3)
                }
                2 -> {
                    present(ARRAYS.random(random))
                    gc(0x0F)
                }
                3 -> code.bytes(BULK, 16, 1)
                4 -> {
                    expression(Kind.ANY)
                    op(0x22, scratch(Kind.ANY))
                    gc(0x14, I31)
                    code.bytes(0x04, 0x7F)
                    op(LOCAL_GET, scratch(Kind.ANY))
                    gc(0x16, I31)
                    gc(if (chance(2)) 0x1D else 0x1E)
                    code.byte(0x05)
                    code.constant(Kind.I32)
                    code.byte(END)
                }
                else -> {
                    expression(Kind.ANY)
                    gc(if (chance(2)) 0x14 else 0x15, COMPOSITES.random(random).heap)
                }
            }
        }

        private fun settle(
            results: List<Kind>,
            keep: Kind?,
        ) {
            var kept = false
            results.reversed().forEach { kind ->
                if (!kept && kind == keep) {
                    kept = true
                    op(LOCAL_SET, scratch(kind))
                } else {
                    keepOrDrop(kind)
                }
            }
            if (keep != null) op(LOCAL_GET, scratch(keep))
        }

        private fun expression(kind: Kind) {
            if (!spend()) {
                leaf(kind)
                return
            }
            if (kind == Kind.EXCEPTION) return leaf(kind)
            val choice = random.nextInt(16)
            if (kind.isReference && choice in 3..11) return reference(kind)
            if (usesObjects && !kind.isReference && choice in 3..11 && chance(3)) return observe(kind)
            when (choice) {
                0, 1, 2 -> leaf(kind)
                3, 4, 5, 6 -> binary(kind)
                7 -> unary(kind)
                8 -> if (kind == Kind.I32) compare() else convert(kind)
                9 -> convert(kind)
                10, 11 -> load(kind)
                12 -> {
                    expression(kind)
                    expression(kind)
                    expression(Kind.I32)
                    if (kind.isReference) {
                        code.bytes(0x1C, 1)
                        code.kind(kind)
                    } else {
                        code.byte(0x1B)
                    }
                }
                13 -> {
                    expression(Kind.I32)
                    code.byte(0x04)
                    blockType(listOf(kind))
                    body(listOf(kind), listOf(kind))
                    code.byte(0x05)
                    body(listOf(kind), listOf(kind))
                    code.byte(END)
                }
                14 -> {
                    val candidates = (0..functions.size).filter { index -> kind in if (index == 0) hostSignature.results else functions[index - 1].results }
                    val index = candidates.randomOrNull(random)
                    if (index == null) leaf(kind) else call(index, kind)
                }
                else -> {
                    val index = local(kind)
                    if (index == null) {
                        leaf(kind)
                    } else {
                        expression(kind)
                        op(0x22, index)
                    }
                }
            }
        }

        private fun leaf(kind: Kind) {
            val local = local(kind)
            val global = globals.indices.filter { index -> globals[index] == kind }.randomOrNull(random)
            when {
                local != null && !chance(3) -> op(LOCAL_GET, local)
                global != null && chance(2) -> op(0x23, global)
                kind == Kind.I32 && chance(8) -> code.bytes(0x3F, 0)
                kind.isReference && chance(3) -> code.nothing(kind)
                else -> code.constant(kind)
            }
        }

        private fun binary(kind: Kind) {
            expression(kind)
            expression(kind)
            when (kind) {
                Kind.I32 -> {
                    val opcode = random.nextInt(0x6A, 0x79)
                    // Few divisions by zero, so that most calls get further than the first division.
                    if (opcode in 0x6D..0x70 && !chance(20)) code.bytes(I32_CONST, 1, 0x72)
                    code.byte(opcode)
                }
                Kind.I64 -> {
                    val opcode = random.nextInt(0x7C, 0x8B)
                    if (opcode in 0x7F..0x82 && !chance(20)) code.bytes(0x42, 1, 0x84)
                    code.byte(opcode)
                }
                Kind.F32 -> {
                    code.byte(random.nextInt(0x92, 0x99))
                    replaceNaN(kind)
                }
                Kind.F64 -> {
                    code.byte(random.nextInt(0xA0, 0xA7))
                    replaceNaN(kind)
                }
                else -> error("not a number")
            }
        }

        private fun unary(kind: Kind) {
            expression(kind)
            when (kind) {
                Kind.I32 -> code.byte(listOf(0x67, 0x68, 0x69, 0xC0, 0xC1).random(random))
                Kind.I64 -> code.byte(listOf(0x79, 0x7A, 0x7B, 0xC2, 0xC3, 0xC4).random(random))
                Kind.F32 -> {
                    code.byte(random.nextInt(0x8B, 0x92))
                    replaceNaN(kind)
                }
                Kind.F64 -> {
                    code.byte(random.nextInt(0x99, 0xA0))
                    replaceNaN(kind)
                }
                else -> error("not a number")
            }
        }

        private fun compare() {
            val kind = NUMBERS.random(random)
            expression(kind)
            if (kind == Kind.I32 && chance(4)) {
                code.byte(0x45)
                return
            }
            if (kind == Kind.I64 && chance(4)) {
                code.byte(0x50)
                return
            }
            expression(kind)
            code.byte(
                when (kind) {
                    Kind.I32 -> random.nextInt(0x46, 0x50)
                    Kind.I64 -> random.nextInt(0x51, 0x5B)
                    Kind.F32 -> random.nextInt(0x5B, 0x61)
                    else -> random.nextInt(0x61, 0x67)
                },
            )
        }

        private fun convert(kind: Kind) {
            val conversion = CONVERSIONS.filter { conversion -> conversion.to == kind && (!conversion.traps || chance(8)) }.random(random)
            expression(conversion.from)
            if (conversion.opcode > 0xFF) code.byte(0xFC)
            code.byte(conversion.opcode and 0xFF)
            if (conversion.makesNaN) replaceNaN(kind)
        }

        private fun load(kind: Kind) {
            address()
            code.byte(
                when (kind) {
                    Kind.I32 -> listOf(0x28, 0x2C, 0x2D, 0x2E, 0x2F).random(random)
                    Kind.I64 -> listOf(0x29, 0x30, 0x31, 0x32, 0x33, 0x34, 0x35).random(random)
                    Kind.F32 -> 0x2A
                    else -> 0x2B
                },
            )
            memoryArgument()
        }

        private fun replaceNaN(kind: Kind) {
            val scratch = scratch(kind)
            op(0x22, scratch)
            code.byte(if (kind == Kind.F32) 0x43 else 0x44)
            if (kind == Kind.F32) code.fixed(0x7FC00000L, 4) else code.fixed(0x7FF8000000000000L, 8)
            op(LOCAL_GET, scratch)
            op(LOCAL_GET, scratch)
            code.byte(if (kind == Kind.F32) 0x5B else 0x61)
            code.byte(0x1B)
        }
    }

    private class Conversion(
        val opcode: Int,
        val from: Kind,
        val to: Kind,
        val makesNaN: Boolean = false,
    ) {
        /** True of the conversions that refuse what does not fit. */
        val traps: Boolean get() = opcode in 0xA8..0xAB || opcode in 0xAE..0xB1
    }

    private companion object {
        const val END = 0x0B
        const val DROP = 0x1A
        const val I32_CONST = 0x41
        const val LOCAL_GET = 0x20
        const val LOCAL_SET = 0x21
        const val REF_NULL = 0xD0
        const val IS_NULL = 0xD1
        const val GC = 0xFB
        const val BULK = 0xFC
        const val I31 = 0x6C
        const val PASSIVE_ELEMENTS = 12
        const val PASSIVE_BYTES = 100

        val FLOATS = listOf(
            0.0,
            -0.0,
            1.0,
            -1.0,
            0.5,
            Double.NaN,
            Double.POSITIVE_INFINITY,
            Double.NEGATIVE_INFINITY,
            Double.MIN_VALUE,
            Double.MAX_VALUE,
            2147483647.0,
            2147483648.0,
            -2147483649.0,
            4294967296.0,
            9.223372036854775807e18,
            1.8446744073709552e19,
        )

        val CONVERSIONS = buildList {
            add(Conversion(0xA7, Kind.I64, Kind.I32))
            for ((base, to) in listOf(0xA8 to Kind.I32, 0xAE to Kind.I64, 0xFC00 to Kind.I32, 0xFC04 to Kind.I64)) {
                for (offset in 0..3) add(Conversion(base + offset, if (offset < 2) Kind.F32 else Kind.F64, to))
            }
            for (opcode in 0xAC..0xAD) add(Conversion(opcode, Kind.I32, Kind.I64))
            for ((base, to) in listOf(0xB2 to Kind.F32, 0xB7 to Kind.F64)) {
                for (offset in 0..3) add(Conversion(base + offset, if (offset < 2) Kind.I32 else Kind.I64, to))
            }
            add(Conversion(0xB6, Kind.F64, Kind.F32, makesNaN = true))
            add(Conversion(0xBB, Kind.F32, Kind.F64, makesNaN = true))
            add(Conversion(0xBC, Kind.F32, Kind.I32))
            add(Conversion(0xBD, Kind.F64, Kind.I64))
            add(Conversion(0xBE, Kind.I32, Kind.F32))
            add(Conversion(0xBF, Kind.I64, Kind.F64))
        }
    }
}
