# Compiling Wasm to machine code: spike findings (2026-12-30)

Can Chasm compile a module to machine code on the user's machine and run it in-process, where JVM classes cannot be
loaded: Kotlin/Native `linuxX64`, and GraalVM native images?

**Yes, and a Kotlin backend is the route to take.** The prototype compiles all of Harper (3,732 functions, 8.4 MB of
Wasm) in about 1.1 s on one core, and runs it 20 times faster than the Kotlin/Native interpreter with identical output.
It is 2,400 lines of Kotlin with no dependency. The largest open questions are its security maturity and the Wasm GC
support that plugins built with Kotlin need.

## Results

Ryzen 9 7950X, Linux, release binary, one thread. Harper checks 300 generated paragraphs of 43 words (12,900 words).

| | Interpreter | Native, no registers | Native | Native, metered |
| --- | --- | --- | --- | --- |
| Harper, first check | 91.9 s | 4.8 s | 3.9 s | 4.0 s |
| Harper, later checks | 51.2 s | 2.9-3.0 s | 2.4-2.5 s | 2.5 s |
| CoreMark | 845 | 15,153 | 24,892 | 23,691 |

"Metered" counts fuel, which Hammer always does: it costs about 2% on Harper and 5% on CoreMark. Every column produced
the same 90,362 characters of Harper output. The text is generated, so these times are comparable with each other but not
with the 45 s, 64 s and 6 s measured earlier in Hammer. The interpreter column is one run of two checks.

| Harper | |
| --- | --- |
| Decode | 0.17 s |
| Front end (Wasm to CIR) | 0.13 s |
| Lowering (CIR to x86_64), about | 0.95 s |
| Machine code | 14.9 MB (18.2 MB without registers) |
| Peak memory of a process that compiles it | 425 MB |

Lowering is single threaded, does every function twice (once to weigh its slots), and has not been profiled.

### Correctness

- The official spec suite passes on `linuxX64` with register allocation on and off: 263 scripts, in which 1,383 modules
  run as machine code and 333 fall back.
- 11 further tests compare machine code with the interpreter where the suite does not reach: random arguments beyond the
  registers, traps, stack exhaustion, host exceptions crossing generated frames, re-entry, a host rewriting a table, and
  fuel running out at the same point for each of 51 budgets.
- A JVM test maps the same bytes with the foreign function API (FFM) and calls them both ways.

The suite found two real bugs on the way: calls that were never linked, and `try_table` handlers that were silently
dropped, because CIR keeps them outside the instruction stream.

## What was built

| Module | |
| --- | --- |
| `compiler/backend-x64` | Common Kotlin. CIR to position independent x86_64 bytes, for the System V calling convention |
| `runtime-native` | `linuxX64`. Maps the code, binds it to an instance, `compile` and `instance`, tests, benchmark |

It reuses CIR, `backend-analysis` (whose "forms" reduce about 700 opcodes to a handful of shapes) and the
`CompiledFunction` hook that `chasm-jit` installs through. `backend-abi` and `backend-analysis` gained native targets,
which needed three small changes to JVM-only code.

- Each CIR slot lives in the stack frame. The most used slots of a function, weighted by loop depth, get a register for
  the whole function: 4, or 10 in a function that calls nothing.
- Everything outside the code is reached through one context block: memory base and size, globals, fuel, stack limit, a
  mirror of table 0, `memmove`, `memset`, and one helper function. Nothing else about the process is in the bytes, so
  they can be cached on disk.
- Imports, `memory.grow` and unusual indirect calls go through the helper. A Kotlin exception never crosses a generated
  frame: the helper keeps it, the code unwinds, and it is thrown again on the other side.
- Hosts can write to any table unannounced, so the mirror is compared with the table on entry and after each outside call.
- A module is compiled whole or not at all; anything unsupported means the interpreter, with the reasons reported.

Supported: integers, floats and conversions, locals, globals, control flow, one memory including bulk copy and fill,
direct, indirect and host calls, multiple results, fuel. Not supported: references and GC, exceptions, tail calls, table
instructions, `memory.init`, multiple memories, interrupts.

To reproduce:

```bash
./gradlew :compiler:backend-x64:jvmTest :runtime-native:linuxX64Test
./gradlew :runtime-native:linkBenchmarkReleaseExecutableLinuxX64
runtime-native/build/bin/linuxX64/benchmarkReleaseExecutable/benchmark.kexe harper harper-grammar.wasm 300 3 native
```

## Routes compared

Only (a) was built and measured. The others are judged from their documentation.

| | Size per platform | Platforms | From GraalVM | Fits Chasm |
| --- | --- | --- | --- | --- |
| **(a) Kotlin backend** | Under 1 MB, not measured apart | x86_64 System V now; each other needs work | Yes, through FFM | Reuses CIR, stores, fuel, limits, fallback |
| (b) Cranelift | Rust library to build and ship; not measured | x86_64, aarch64, s390x, riscv64 | Through FFM | Needs a Rust shim and a CIR to CLIF translator |
| (b) MIR | 554 KB of generator | x86_64 and aarch64 Linux and macOS, x86_64 Windows | Through FFM | MIT. Needs C interop and a CIR to MIR translator |
| (b) LLVM ORC | 130-143 MB shared library here | All | Through FFM | Far too large |
| (b) DynASM | Tiny | x86, x64, ARM, ARM64, PPC, MIPS | Through FFM | Only an assembler: replaces the 300 easiest lines |
| (c) Wasmtime | 12-30 MB of compressed C API release | Tier 1 on x86_64, tier 2 on aarch64 Linux and macOS, tier 3 on aarch64 Windows | Through FFM | A second engine beside Chasm |
| (c) WAMR | 15-27 MB `iwasm` releases; its fast JIT is x86_64 only | Broad | Through FFM | A second engine; its GC is incomplete |
| (d) Emit C or LLVM IR | A bundled compiler | Wherever one runs | Yes | Plugins compile on users' machines, which have no compiler |

Sources: [Wasmtime tiers](https://docs.wasmtime.dev/stability-tiers.html) and
[releases](https://github.com/bytecodealliance/wasmtime/releases),
[WAMR](https://github.com/bytecodealliance/wasm-micro-runtime) and its
[build options](https://github.com/bytecodealliance/wasm-micro-runtime/blob/main/doc/build_wamr.md),
[MIR](https://github.com/vnmakarov/mir), [DynASM](https://luajit.org/dynasm.html).

**Wasmtime is the serious alternative.** It should run faster code, and its sandbox is fuzzed and maintained by a team. It
costs 12-30 MB for each platform, a native library for Hammer to build, sign and update, and a second implementation of
the plugin host whose fuel, limits, traps and GC must be kept in step with Chasm on Android and the JVM. Choose it if
plugins become hostile rather than merely untrusted, or if maintaining a code generator is unacceptable.

**MIR** is the fallback if a single-pass backend proves too slow: it optimises, and is small. No Wasm front end exists
for it.

Prior art: upstream's `codex/kotlin-source-aot` generates Kotlin source, so it needs the Kotlin compiler and class
loading, and does not help here. [Chicory Redline](https://github.com/roastedroot/chicory-redline) runs Cranelift ahead of
time and calls its output through FFM from Java 25, which supports the GraalVM half of this approach.

## Operating system limits

- **Linux:** none met. Code is mapped writable, then made executable, and is never both. SELinux policies that deny
  `execmem` or `execmod` were not tested. [Flathub's requirements](https://docs.flathub.org/docs/for-app-authors/requirements)
  mention no restriction.
- **macOS:** the hardened runtime needs the
  [`allow-jit`](https://developer.apple.com/documentation/bundleresources/entitlements/com.apple.security.cs.allow-jit)
  entitlement and `MAP_JIT`, and Apple silicon needs
  [`pthread_jit_write_protect_np`](https://developer.apple.com/documentation/apple-silicon/porting-just-in-time-compilers-to-apple-silicon)
  around writes. An Apple engineer on the developer forums says the Mac App Store does
  not restrict JIT; confirm that before relying on it.
- **Windows:** needs `VirtualAlloc` and `VirtualProtect`, the Windows x64 calling convention at the entry and helper, and
  stack probes. [Arbitrary Code Guard](https://learn.microsoft.com/en-us/windows/win32/api/winnt/ns-winnt-process_mitigation_dynamic_code_policy)
  blocks it only in processes that opt in. For MSIX, whether a full trust app needs the
  [`codeGeneration`](https://learn.microsoft.com/en-us/windows/apps/package-and-deploy/app-capability-declarations)
  capability is unclear and must be tried.

## Security

An interpreter bug usually throws. A code generator bug can let a plugin read, write or run anything in the process.

- **Bounds.** Every access is checked against the current size with 64-bit arithmetic, so no 32-bit address can wrap. There
  is no guard region behind the check. [Wasmtime](https://docs.wasmtime.dev/security.html) adds 2 GB guards precisely
  because its own compiler has had sign extension bugs. The native memory reservation makes that cheap to add, and it
  should be added before this ships.
- **Unspecified upper bits.** An i32 slot defines only its low half, so an address or index must be zero extended when it
  is read. That rule is the likeliest source of an escape, and the first thing to fuzz.
- **Stack.** Every prologue checks a limit, including for frames of any size. The budget assumes the thread has that much
  stack left. A host calling from a small thread needs the real limit.
- **Indirect calls.** The element's index and type are both checked before its code address is used.
- **Speculation.** There are no Spectre mitigations.
- **Cache.** Cached machine code runs with the app's full rights. It must be keyed by the module's hash, `NativeAbi.VERSION`
  and the CPU features used, and be written where plugins cannot reach. A plugin package must never supply it.
- **Crashes.** Generated frames have no unwind tables, so a crash inside one ends a native stack trace.

Before release: differential fuzzing against the interpreter, guard pages, and a setting to turn compilation off.

## What Harper still needs

As first built for arithmetic, memory and direct calls, the backend refused 1,302 of Harper's 3,732 functions for three
things: `call_indirect` (2,565 sites), `memory.copy` (3,576) and `memory.fill` (550). All three were added, and Harper runs.

To run it inside Hammer:

1. **Interrupts.** Hammer's stores set `interruptible = true`, which this falls back on. Another thread has to be able to
   set a flag that generated code reads, so `Interrupt.requested` must be backed by native memory. The check belongs next to
   the fuel one and should cost about as much.
2. **A disk cache.** It saves about 1 s for each load of Harper. `NativeCode` is a byte array and three int arrays.
3. **Hammer's glue:** a `ModuleCompiler` for `linuxX64` in `plugins/wasmhost`.

The memory, table and stack limits are enforced by the store and the shared accounting. Only the default limits have been
tested here.

Other plugins: all six built with Rust compile whole (Harper, LanguageTool, name checker, plaintext, simple grammar and
style). The nine built with Kotlin/Wasm do not, because nearly every function handles GC references. The collector finds
those on Chasm's value stack, so generated code must keep them there, or publish them before anything that can allocate,
as the JVM backend does. That is the largest single piece of remaining work.

## Could a GraalVM image run the same code?

Yes, for a small module: a GraalVM CE 25.0.5.1 image on Linux x64 ran `ForeignCallTest`'s module, compiling it at run time
and calling it both ways. Harper and the full runtime have not been tried there. The order of work is now in
[NATIVE_CODEGEN_PLAN.md](NATIVE_CODEGEN_PLAN.md).

- From GraalVM 25, FFM is on by default in native images on Linux x64 and aarch64, Windows x64 and macOS aarch64, but
  [every signature must be registered when the image is built](https://www.graalvm.org/jdk25/reference-manual/native-image/native-code-interoperability/ffm-api/).
  This needs a fixed handful whatever the plugin: `mmap`, `mprotect`, `munmap`, the entry and the helper.
- macOS x64 is not on that list and would keep the interpreter.
- What `NativeModule` does in about 250 lines has to be written again for the JVM, over FFM. The compiler is already
  common code. Chasm's JVM memory is a direct buffer whose address can be taken.
- The library targets Java 17, so this would be a module of its own that needs Java 22 or later.
- An exception that escapes an upcall ends the process, so the helper must catch everything, as the native one does.

## Remaining work

The plan has the order and detail.

Supported CPUs also need deciding: the code assumes x86-64-v2 (SSE4.1 and POPCNT) and does not check for it.

## Recommendation

Continue with the Kotlin backend, on `linuxX64` first, behind a setting, for Rust plugins. The measured gain is already
large enough that a better optimiser is not worth a dependency, and an unsupported module only loses speed.

GraalVM is the native host Hammer will ship, so its runtime comes next, before aarch64. Reconsider Wasmtime if it proves too
slow, or if fuzzing turns up escapes faster than they can be fixed.
