import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType

plugins {
    alias(libs.plugins.kotlin.multiplatform)

    alias(libs.plugins.conventions.kotlin)
    alias(libs.plugins.conventions.linting)
    alias(libs.plugins.conventions.publishing)
    alias(libs.plugins.conventions.sweet)

    alias(libs.plugins.kotlinx.test.resources)
}

sweet {
    scriptRunner = "io.github.charlietap.chasm.script.ChasmScriptRunner"
    testPackageName = "io.github.charlietap.chasm.native.testsuite"
}

// The interpreter's script runner, instantiating through this module instead.
val scriptRunner = tasks.register<Sync>("scriptRunner") {
    val replacement = "import io.github.charlietap.chasm.native.script.store"
    from(rootProject.layout.projectDirectory.dir("chasm/src/commonTest/kotlin")) {
        include("io/github/charlietap/chasm/script/**")
        filter { line -> line.replace("import io.github.charlietap.chasm.embedding.store", replacement) }
    }
    // Gradle does not track what a filter does.
    inputs.property("replacement", replacement)
    into(layout.buildDirectory.dir("generated/scriptRunner"))
}

// A few fixtures are in both of the test resource directories used below, with the same contents.
tasks.withType<Copy>().configureEach {
    if (name.endsWith("CopyResources")) duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}

// The foreign function API is final from Java 22.
kotlinConventions {
    jvmBytecodeVersion.set(22)
}

kotlin {
    jvm {
        val main = compilations["main"]
        compilations.create("benchmark") { associateWith(main) }
    }

    linuxX64()
    // For running arm64 code on an x86_64 machine, under an emulator.
    linuxArm64()

    targets.withType<KotlinNativeTarget>().configureEach {
        compilerOptions {
            optIn.add("kotlin.experimental.ExperimentalNativeApi")
            optIn.add("kotlinx.cinterop.ExperimentalForeignApi")
        }
        val main = compilations["main"]
        val benchmark = compilations.create("benchmark") { associateWith(main) }
        binaries.executable("benchmark", listOf(NativeBuildType.RELEASE)) {
            compilation = benchmark
            entryPoint = "io.github.charlietap.chasm.native.benchmark.main"
        }
    }

    compilerOptions {
        optIn.add("io.github.charlietap.chasm.InternalChasmApi")
    }

    sourceSets {
        commonMain {
            dependencies {
                api(projects.chasm)
                api(projects.embeddingApi)

                implementation(projects.ast)
                implementation(projects.cir)
                implementation(projects.compiler.backendAnalysis)
                implementation(projects.compiler.backendNative)
                implementation(projects.compiler.frontend)
                implementation(projects.decoder)
                implementation(projects.embeddingRuntime)
                implementation(projects.executor.callCore)
                implementation(projects.executor.instantiator)
                implementation(projects.runtime.host)
                implementation(projects.libs.parallel)
                implementation(projects.libs.parallelCoroutines)
                implementation(projects.memory)
                implementation(projects.module)
                implementation(projects.moduleDeclarations)
                implementation(projects.gc)
                implementation(projects.runtime.address)
                implementation(projects.runtime.compiledFormat)
                implementation(projects.runtime.core)
                implementation(projects.runtime.encoding)
                implementation(projects.runtime.operations)
                implementation(projects.runtime.resources)
                implementation(projects.runtime.value)
                implementation(projects.typeSystem)
                implementation(libs.kotlinx.coroutines.core)
                implementation(libs.result)
            }
        }

        listOf("jvmBenchmark", "linuxX64Benchmark", "linuxArm64Benchmark").forEach { name ->
            named(name) {
            kotlin.srcDir("src/benchmark/kotlin")
            dependencies {
                implementation(projects.ast)
                implementation(projects.chasm)
                implementation(projects.compiler.frontend)
                implementation(projects.config)
                implementation(libs.kotlinx.coroutines.core)
                implementation(libs.result)
                implementation(libs.kotlinx.io.core)
            }
        }
        }

        commonTest {
            kotlin.srcDir(scriptRunner)
            resources.srcDir(rootProject.layout.projectDirectory.dir("chasm/src/commonTest/resources"))

            // The tests every engine runs.
            kotlin.srcDir(rootProject.layout.projectDirectory.dir("test/integration/src/commonTest/kotlin"))
            resources.srcDir(rootProject.layout.projectDirectory.dir("test/integration/src/commonTest/resources"))

            languageSettings.optIn("io.github.charlietap.chasm.ExperimentalChasmApi")
            dependencies {
                implementation(projects.ast)
                implementation(projects.chasm)
                implementation(projects.cir)
                implementation(projects.compiler.backendNative)
                implementation(projects.compiler.frontend)
                implementation(projects.config)
                implementation(projects.decoder)
                implementation(projects.libs.parallel)
                implementation(projects.runtime.core)
                implementation(projects.runtime.host)
                implementation(projects.typeSystem)
                implementation(projects.test.fixture.typeSystem)
                implementation(projects.runtime.address)
                implementation(projects.runtime.value)
                implementation(projects.validator)
                implementation(libs.kotlinx.coroutines.test)
                implementation(libs.kotlinx.io.core)
                implementation(libs.kotlinx.serialization)
                implementation(libs.kotlinx.test.resources)
                implementation(libs.result)
                implementation(libs.sweet.lib)
            }
        }
    }
}

tasks.named<Test>("jvmTest") {
    // The backend's code runs nowhere else.
    val system = System.getProperty("os.name")
    enabled = when (System.getProperty("os.arch")) {
        "amd64" -> system == "Linux" || system.startsWith("Windows")
        "aarch64" -> system == "Linux" || system.startsWith("Mac")
        else -> false
    }
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    // Also limits the memory objects are in. Generated modules recurse while holding arrays, and twice as deep on arm64,
    // where a thread's stack is 2 MB.
    maxHeapSize = "2g"
}

configure<PublishingConventionsExtension> {
    name = "runtime-native"
    description = "Compiles wasm modules to native machine code and instantiates them on Chasm's runtime"
}
