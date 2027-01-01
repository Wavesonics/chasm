# Native code generation: implementation plan

Turns the spike ([findings](NATIVE_CODEGEN_SPIKE.md)) into something Hammer can ship: interrupts, Wasm GC for the
Kotlin plugins, Windows x64 and macOS arm64.

**Done means:** every plugin runs as machine code on Linux x64, Windows x64 and macOS arm64, under Hammer's own store
settings, with the same output as the interpreter, and anything unsupported still falls back.

## What shapes the plan

1. **GC is easier than the spike said, for Hammer.** Hammer uses `GCStrategy.ARENA`, which frees objects when a call
   returns and never during it. Compiled code then has no roots to report. Only `TRADITIONAL` stores need that.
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

### 4. One lowering, then Windows x64 (done 2026-12-31, except in Hammer on Windows)

- **The split.** `compiler/backend-native` has one `FunctionLowerer` for frames, slots, copies, traps, control flow and calls.
  A `Machine` gives it registers, an entry stub and about 20 operations. The x86_64 code for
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

**Tested on Windows:** the `native-codegen.yml` workflow runs the JVM tests on Windows Server 2025, with registers on and off.
The same 1,614 modules compile there, and 5,000 fuzzed modules showed no difference from the interpreter.

**Still to do, on Windows:** the plugin comparison, then Harper in the Windows image, and an MSIX build.

### 5. arm64, then macOS (done 2026-12-31, except in a signed Hammer)

- **An arm64 machine** beside the x86_64 one. Division checks for zero and overflow, as the processor does not trap. A
  conditional branch reaches 1 MB, so a function that may be larger is lowered with longer ones.
- **macOS** writes code to ordinary memory and then makes it executable, as the other systems do. `MAP_JIT` does not work
  inside a JVM: a thread that may write such memory cannot run HotSpot's own code, and the system function that avoids
  this cannot be found at run time. Apple documents `allow-unsigned-executable-memory` for this. On CI's Macs a hardened,
  ad hoc signed image also ran machine code with `allow-jit` alone, but they may enforce less than a user's Mac, so Hammer
  should ask for both until that is tried. Where the system refuses, modules are interpreted.

**Tested:** the suite and plugins on Linux arm64 under the emulator, and the JVM tests on real arm64 Macs and Linux machines
in CI, with registers on and off.

**A GraalVM image on macOS**, hardened and built with the same GraalVM as Hammer, compiles and runs CoreMark in CI: 13,256 with
registers and 11,271 when metered. The runs with interrupts and interpreted reported 0, most likely because CoreMark's timed
part fell short of the 10 seconds it demands, so there is no score for them.

**Not tested:** a signed and notarised build, a Mac App Store build, and Harper in Hammer on a Mac. They need a Mac and a signing
identity.

### 6. GC for the Kotlin plugins (done 2026-12-31)

All nine Kotlin plugins compile, and give the interpreter's output. Third call in a GraalVM image on Linux, under Hammer's
store settings, on a Ryzen 9 7950X:

| Plugin | Interpreted | Compiled |
| --- | --- | --- |
| reading-level | 1,434 ms | 245 ms |
| ao3 | 786 ms | 205 ms |
| bare-markdown | 325 ms | 71 ms |
| fantasy-names | 21.8 ms | 5.7 ms |
| mcp | 20.2 ms | 9.4 ms |
| first-meeting | 10.5 ms | 2.2 ms |
| scifi-names | 5.8 ms | 1.4 ms |
| real-names | 1.03 ms | 0.20 ms |
| character-interview | 0.58 ms | 0.10 ms |

- **Objects.** The heap's words are in native memory on a JVM, and in arrays that do not move on Kotlin/Native. Generated code
  reads and writes fields, elements and lengths itself. Allocation, bulk operations and the first test of each type go
  through the helper.
- **Casts.** Each cast remembers its answer for each type it has seen, in one byte.
- **Globals.** Kotlin modules have 1,200 to 1,500 globals, and copying them at each host call took most of the time. Those that a
  module neither imports nor exports now stay in native memory. They are written back before a collection, or when a host
  looks one up by index.
- **Exceptions.** A `try` region records a handler in the frame. A throw, or a helper call that raised, jumps to the newest.
- **`TRADITIONAL` stores work too.** The collector scans the stacks of generated code for anything that could be a reference,
  so some garbage may live longer. Tests collect at every allocation, and fail if the scan is removed.
- **Tail calls** use no stack, except to an import or another module's function, which is an ordinary call and then a return.

The interpreter's heap on a JVM is as fast as before: field and element reads and writes, allocation and collection were each
within the variation between runs.

**Still interpreted:** 87 of the suite's 1,947 modules: 85 have several memories and 2 use wide arithmetic.

In CI, macOS, Windows and arm64 Linux each compiled 1,860 of the suite's modules, with registers on and off.

### 7. Ship in Hammer (done 2026-12-31 on a copy of Hammer, which has not taken the change)

- **Fuzzing** now covers objects, exceptions, tables of references and tail calls, under every collection strategy. Four bugs
  planted in the compiler and runtime were each found within 2,400 modules. It found four real ones, all fixed:
  - The validator refused `return_call_ref` with results of different types.
  - A collection freed objects held by the callers of a host function that called back in.
  - A collection freed objects that interpreted code held after a call had returned. Hammer avoids `TRADITIONAL` because it
    "corrupts live Kotlin/Wasm objects", which this may be.
  - Compiled code gave no trace when the guest heap was full.
- **`compileInParallel`** uses up to 6 threads and generates the same bytes as `compile`.
- **`save` and `loadCompilation`** turn code into bytes and back. Code is refused if it is damaged, or for another module,
  target, `NativeAbi.VERSION` or set of options. CPU features are not in the key, as the code needs the same ones everywhere
  and they are checked at run time. The checksum is no defence against someone who can write the file.
- **A test pins the generated code** of 200 modules for each target, so that it cannot change without a new version.
- **Hammer:** a `ModuleCompiler` for desktops on Java 22 or later, a file of code for each plugin outside what plugins can
  write, a `compilePlugins` setting with no switch in the UI, and the log line that Android already had.

| Best of 10 on a JVM, Ryzen 9 7950X | One thread | 6 threads | Load |
| --- | --- | --- | --- |
| harper-grammar | 334 ms | 98 ms | 10.8 ms |
| reading-level | 33 ms | 13.9 ms | 1.4 ms |
| plaintext | 3.9 ms | 4.4 ms | 0.1 ms |

**Dropped: interpreting while compiling.** Compiling for the first time in a process took at most 0.7 s, and loading at most
18 ms, while Harper's first check takes 14 s interpreted. Waiting is faster, and needs no switch in the middle of a module.

**Hammer's own tests:** all 405 modules they load were compiled. 11 of 240 tests fail, and the same 11 fail in Hammer as it is,
since the plugins they ran were built from other sources. Three tests of cancelling needed more work to cancel, as compiled
calls finished first.

**ProGuard**, which Hammer's release build uses, removed the function that generated code calls. `runtime-native` now ships the
rule that keeps it, and plugins ran correctly after shrinking with Hammer's rules.

**Not tested:** a packaged Hammer on any system, and the Android side of the changed interface. A fault in generated code would
close Hammer, and its crash guard covers loading a plugin but not calling one.

## Risks

| Risk | Sign | Response |
| --- | --- | --- |
| Calls through FFM are too slow for chatty plugins | Milestone 2 measurements | Batch host calls, or keep those plugins interpreted |
| Store review rejects JIT on macOS or MSIX | Milestone 4 and 5 test builds | Interpret in store builds only |
| Miscompilation lets a plugin escape | The fuzzer | Fix, or fall back to Wasmtime |
| Upstream does not want this | Ask before milestone 4 | Keep it as separate modules on the fork |
