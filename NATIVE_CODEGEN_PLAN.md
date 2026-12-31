# Native code generation: implementation plan

Turns the spike ([findings](NATIVE_CODEGEN_SPIKE.md)) into something Hammer can ship: interrupts, Wasm GC for the
Kotlin plugins, Windows x64 and macOS arm64.

**Done means:** every plugin runs as machine code on Linux x64, Windows x64 and macOS arm64, under Hammer's own store
settings, with the same output as the interpreter, and anything unsupported still falls back.

## What shapes the plan

1. **GC is easier than the spike said, for Hammer.** Hammer uses `GCStrategy.ARENA`, which frees objects when a call
   returns and never during it. Compiled code then has no roots to report. Only `TRADITIONAL` stores need that, and
   they can keep the interpreter at first.
2. **The hard part of GC is speed.** Objects live in Kotlin `LongArray`s that generated code cannot address. Going through
   the helper for each field read would be correct but slow, so the heap's words must move to native memory.
3. **Three targets need one lowering.** The spike writes x86_64 directly from about 200 places. Copying that for arm64 would
   mean writing GC twice, so the split comes before both.
4. **GraalVM is the host that ships, on every platform** (decided 2026-12-30). Hammer's Kotlin/Native UI is not planned
   for. So the JVM target of `runtime-native`, over FFM, is the product. Its Kotlin/Native target shares nearly all
   the code and stays as the quickest way to test, on Linux x64 and emulated arm64. It is not ported to Windows or macOS.
5. **Arm64 can be developed on the Linux PC.** Kotlin's toolchain includes an arm64 emulator, checked to work here.
   Windows and macOS need real machines or CI.

## Milestones

Each ends with the spec suite green with registers on and off, the interpreter comparison tests, and a commit series
that could be reviewed alone.

### 0. Baseline (done 2026-12-30)

`benchmark plugins <cases>` runs each plugin interpreted and compiled under Hammer's store settings and compares the output.
`runtime-native/tools/hammer-cases.py` makes the cases from a hammer-plugins checkout: requests for a generated novel of 40
scenes and 85,000 words, and 12 paragraphs for Harper. Later calls, interpreted and then compiled, on a Ryzen 9 7950X:

| Plugin | Interpreted | Compiled |
| --- | --- | --- |
| reading-level (Kotlin) | 1.8 s | |
| ao3 (Kotlin) | 1.0 s | |
| bare-markdown (Kotlin) | 0.42 s | |
| fantasy-names, mcp, first-meeting, scifi-names, real-names, character-interview (Kotlin) | 1-36 ms | |
| harper-grammar, first call | 18.9 s | 0.88 s |
| harper-grammar | 0.77 s | 0.04 s |
| simple-grammar | 1.8 s | 0.09 s |
| style | 0.77 s | 0.05 s |
| name-checker | 0.44 s | 0.03 s |
| plaintext | 0.12 s | 0.03 s |

Outputs are the same both ways. LanguageTool compiles, but needs a network, so it is not run. encyclopedia-import has no build
here. The larger Kotlin plugins make 87,000 to 141,000 host calls each, which cost little through FFM (milestone 2).

**Decided:** milestone 6 is worth it only for reading-level and ao3 on long projects, so it stays last.

### 1. Interrupts (done 2026-12-30)

An interruptible store's `Interrupt` has a signal, one native word that follows `requested`. A checkpoint compares it with
zero and traps with `Interrupted`. It costs 2 to 3% on Harper. The JVM runtime shares it.

`runtime-native` also runs the integration tests that every engine shares.

### 2. GraalVM image on Linux (done 2026-12-30)

`runtime-native` has a JVM target (Java 22 or later). Only mapping code, calling it, being called by it, and reading native
memory differ between the hosts; the rest is one copy, so there is no separate `runtime-ffm` module. On a JVM it passes the
spec, integration and comparison tests with the same 1,614 modules compiled, registers on and off. On anything but x86_64
Linux and Windows it reports the machine as unsupported, and modules are interpreted.

Harper in Hammer's own image, through Hammer's `ExtismPlugin`, checking the 12 paragraphs (GraalVM CE 25.0.5.1, Ryzen 9 7950X):

| | Interpreted | Compiled |
| --- | --- | --- |
| Load, compiling included | 0.3-0.5 s | 0.9 s |
| First check | 14.0-14.1 s | 0.9 s |
| Later checks | 0.56-0.58 s | 0.036-0.038 s |

The benchmark in an image of its own repeats every call about as fast as Kotlin/Native does. plaintext makes 139,000 host calls in
24 to 30 ms, all included.

- **Calls are cheap only if the image initializes `ForeignCalls` at build time.** Entering code takes 2 ns, and 3,700 ns
  otherwise. The jar's `native-image.properties` asks for that, and its `reachability-metadata.json` registers every
  downcall and the upcall. A call back into Kotlin takes 17 ns.
- **The first long check is slower in an image:** 5.1 s against 4.2 s for 300 paragraphs. Later checks take 2.6 s on both. No
  garbage was collected and the runtime's helpers took 7 ms, so the time goes in the machine code. The cause is not known.
- Hammer needs a `ModuleCompiler` of about 10 lines, and Chasm built from this branch. It was tried in a clone, with an entry point
  that only runs the plugin: the app's window was not opened, and the image was not packaged.

**Decided:** fast enough, so Wasmtime is not needed.

### 3. Safety net (done 2026-12-31)

- **Guard pages.** A memory that a compiled module defines sits at the start of 8 GiB of reserved addresses, which is as far
  as a 32-bit address plus offset can reach. Only its current pages can be touched, so a wrong bounds check would end the
  process instead of corrupting it. If the addresses cannot be reserved, it gets an ordinary memory.
- **Real stack limits.** Each entry gives the code the bounds of the thread's own stack, less a reserve for the host
  functions it calls. The code checks that it is on that stack, because a virtual thread can move to another just before it
  enters. Where the bounds cannot be found, the assumed limit still applies.
- **CPU check and off switch.** `compile` reports the machine as unsupported without SSE4.1 and POPCNT, or if it may not run
  code it made. `CHASM_NATIVE=off`, or `-Dchasm.native=off` on a JVM, sends every module to the interpreter.
- **Full traces.** With `debugInfo`, a trap reports every function that was running and the access that failed, as the
  interpreter does. No shared integration test is excluded now.
- **Fuzzer.** `DifferentialFuzzTest` generates modules, runs each interpreted and compiled, with and without registers, and
  compares results, traps, traces, fuel, memory and globals. The suite runs 300; `CHASM_FUZZ_COUNT` and
  `CHASM_FUZZ_SEED` run more. It catches each of four bugs planted in the backend: a bounds check one byte short, a
  register not saved, a copy that overwrites its own source, and a wrong trace position.

**What it found.** No miscompilation in 50,500 modules. It did find a bug in Chasm's front end, which also stopped the
interpreter and the JVM backend: a valid module was refused if a loop took parameters just after a `select` by a constant.
That is fixed. A separate stress test found that code entered from virtual threads crashed the JVM, which led to the check above.

**Not covered:** the generator makes only what the backend supports, and no memory64 or `start` functions. On a JVM a memory that
a module imports is still a file mapping in the temporary directory, and if that fills up, touching a new page would probably
end the process. Not tried.

### 4. One lowering, then Windows x64 (code done 2026-12-31, not yet run on Windows)

- **The split.** `compiler/backend-native` has one `FunctionLowerer` for frames, slots, copies, traps, control flow and calls.
  A `Machine` gives it registers, an entry stub and about 20 operations, and arm64 will be the next one. The x86_64 code for
  Linux is byte-identical to before in 3,984 modules, each compiled with all 16 combinations of options.
- **Windows convention.** `NativeTarget.X64_WINDOWS` differs where the code meets C: argument registers, 32 bytes of shadow
  space, and RSI and RDI saved. A frame of nearly a page or more touches each of its pages in order.
- **Windows system calls.** The JVM target of `runtime-native` maps code and guarded memories with `VirtualAlloc`, and reads the
  stack's bounds with `GetCurrentThreadStackLimits`.

**Tested on Linux:** `WindowsConvention`, in the tests, puts a small function between the host and the code wherever they call
each other, which translates between the conventions, overwrites what the callee may, and stops the process if RSI, RDI or
the stack's alignment is wrong. `CHASM_NATIVE_CONVENTION=windows` runs the suite this way. It passes with registers on and off,
with the same 1,614 modules compiled, and 25,000 fuzzed modules showed no difference. Leaving out the shadow space, the
saved registers or a correct page touch each made it fail.

**Still to do, on Windows:** the system calls and the growth of a real Windows stack have never run. Run the suite and the
plugin comparison on a JVM, then Harper in the Windows image, and an MSIX build. The repository's Windows CI job runs only
`mingwX64Test`, which does not include this backend, so CI needs a job for `:runtime-native:jvmTest`.

### 5. arm64, then macOS

- **An arm64 implementation** of the machine operations, tested on `linuxArm64` under the emulator. Points that differ:
  division does not trap, so zero and overflow are checked; population count goes through a vector register; immediates
  and offsets are shorter; conditional branches reach 1 MB, which Harper's largest functions must be checked against; the
  instruction cache must be flushed.
- **macOS:** `MAP_JIT`, `pthread_jit_write_protect_np` around writes, `sys_icache_invalidate`, 16 KB pages, and x18 left
  alone. The host app needs the `allow-jit` entitlement.
- These go in the JVM target of `runtime-native`. The writing and flushing must happen on one thread with no JVM code between, so may need a
  small precompiled function.

**Tests:** the emulated suite on every change; the suite, plugins and benchmarks on a JVM on a real Mac; one signed, notarised build
and one Mac App Store build that start and run Harper.

### 6. GC for the Kotlin plugins

- **6a. Complete, not fast.** References as ordinary slots; structs, arrays, casts, `call_ref`, `memory.init`, table
  instructions and tail calls, through the helper wherever that is simplest. Refuse GC modules in `TRADITIONAL` stores.
- **6b. Exceptions.** Entering a `try` region records a handler (stack pointer and resume address) in the context block. A
  throw, or a call out that raised, jumps to the newest matching one.
- **Gate:** all nine plugins match the interpreter. Measure them.
- **6c. Fast.** Move the heap's object words to native memory, on the JVM too, behind the current heap class, then read and write
  fields, lengths and elements inline, and test common casts inline. Allocation stays in the helper unless it dominates.
- **6d. `TRADITIONAL`,** only if someone needs it: publish references to a native root stack that the collector also
  scans, using the root analyses in `backend-analysis`.

**Tests:** the suite's GC and exception scripts must stop falling back. Hosts that call back in need care, since a nested call
returning must not free what its caller's compiled frames still hold.

### 7. Ship in Hammer

- A disk cache keyed by module hash, `NativeAbi.VERSION`, target, CPU features and fuel setting, in a folder plugins cannot
  write. A damaged or mismatched entry is recompiled.
- Lowering on several threads, and compiling in the background while the interpreter serves the first call.
- A `ModuleCompiler` for the GraalVM image, a setting, and a log line when a plugin falls back.
- `wasmhost`'s tests run with every plugin compiled.

## Order

0 to 4 run in sequence. 5 and 6 are independent once 4 is done: 5 first gives Mac users Harper, 6 first gives Linux and
Windows users the Kotlin plugins. **5 first** is suggested, as Harper is the plugin known to be slow.

## Risks

| Risk | Sign | Response |
| --- | --- | --- |
| Calls through FFM are too slow for chatty plugins | Milestone 2 measurements | Batch host calls, or keep those plugins interpreted |
| Moving the GC heap to native memory slows the interpreter or the JVM and Android backends | Existing GC benchmarks | Make storage selectable per store |
| Store review rejects JIT on macOS or MSIX | Milestone 4 and 5 test builds | Interpret in store builds only |
| Miscompilation lets a plugin escape | The fuzzer | Fix, or fall back to Wasmtime |
| Upstream does not want this | Ask before milestone 4 | Keep it as separate modules on the fork |

## Decision needed

**Where do Windows and macOS tests run?** The repo's workflows already run both, but using them means pushing a branch to the
fork. Otherwise real machines are needed. Not needed until milestone 4.

GraalVM needs no installing: Hammer's image build has already downloaded one to `~/.gradle/nucleus/graalvm`.
