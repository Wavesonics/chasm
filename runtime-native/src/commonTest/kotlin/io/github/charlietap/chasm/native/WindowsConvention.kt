package io.github.charlietap.chasm.native

import io.github.charlietap.chasm.compiler.backend.native.NativeTarget

/**
 * Runs code for Windows x64 on a System V host, through functions that call by one convention and are called by the other.
 * They also misuse everything the convention lets them, and stop the process if the code breaks its side of it.
 */
internal object WindowsConvention : ConventionBridge {
    override val target = NativeTarget.X64_WINDOWS

    // Those made are never freed, as code that uses one can outlive whatever asked for it.
    private val made = HashMap<Pair<String, Long>, ExecutableMemory>()

    override fun entry(address: Long): Long = translate(ENTRY, address)

    override fun function(address: Long): Long = translate(FUNCTION, address)

    private fun translate(
        template: String,
        address: Long,
    ): Long = made.getOrPut(template to address) {
        val target = List(Long.SIZE_BYTES) { index -> (address ushr (index * Byte.SIZE_BITS)).toByte() }
        val (before, after) = template.split("|").map { half -> half.trim().split(" ").map { byte -> byte.toInt(16).toByte() } }
        ExecutableMemory((before + target + after).toByteArray())
    }.address

    // sub rsp, 56; mov [rsp+32], r8; mov r9, rcx; mov r8, rdx; mov rdx, rsi; mov rcx, rdi
    // mov esi, 0x51515151; mov edi, 0xd1d1d1d1; mov rax, <address>; call rax
    // ud2 unless esi and edi are unchanged; add rsp, 56; ret
    private const val ENTRY =
        "48 83 ec 38 4c 89 44 24 20 49 89 c9 49 89 d0 48 89 f2 48 89 f9 be 51 51 51 51 bf d1 d1 d1 " +
            "d1 48 b8 | " +
            "ff d0 81 fe 51 51 51 51 75 0d 81 ff d1 d1 d1 d1 75 05 48 83 c4 38 c3 0f 0b"

    // ud2 unless the stack was aligned; overwrite the 32 bytes of shadow space
    // push rsi; push rdi; sub rsp, 8; mov rdi, rcx; mov rsi, rdx; mov rdx, r8; mov rax, <address>; call rax
    // overwrite rcx, rdx and r8 to r11; add rsp, 8; pop rdi; pop rsi; ret
    private const val FUNCTION =
        "40 f6 c4 08 74 49 48 89 64 24 08 48 89 64 24 10 48 89 64 24 18 48 89 64 24 20 56 57 48 83 " +
            "ec 08 48 89 cf 48 89 d6 4c 89 c2 48 b8 | " +
            "ff d0 b9 0c 0c 0c 0c 89 ca 41 89 c8 41 89 c9 41 89 ca 41 89 cb 48 83 c4 08 5f 5e c3 0f 0b"
}

/** Makes every module compiled from now on follow the Windows convention, if `CHASM_NATIVE_CONVENTION` is `windows`. */
internal fun useRequestedConvention() {
    if (environmentVariable("CHASM_NATIVE_CONVENTION") == "windows") conventionBridge = WindowsConvention
}
