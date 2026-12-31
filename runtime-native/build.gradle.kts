import org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType

plugins {
    alias(libs.plugins.kotlin.multiplatform)

    alias(libs.plugins.conventions.kotlin)
    alias(libs.plugins.conventions.linting)
    alias(libs.plugins.conventions.sweet)

    alias(libs.plugins.kotlinx.test.resources)
}

sweet {
    scriptRunner = "io.github.charlietap.chasm.script.ChasmScriptRunner"
    testPackageName = "io.github.charlietap.chasm.native.testsuite"
}

// The interpreter's script runner, instantiating through this module instead.
val scriptRunner = tasks.register<Sync>("scriptRunner") {
    val replacement = "import io.github.charlietap.chasm.native.script.instance"
    from(rootProject.layout.projectDirectory.dir("chasm/src/commonTest/kotlin")) {
        include("io/github/charlietap/chasm/script/**")
        filter { line -> line.replace("import io.github.charlietap.chasm.embedding.instance", replacement) }
    }
    // Gradle does not track what a filter does.
    inputs.property("replacement", replacement)
    into(layout.buildDirectory.dir("generated/scriptRunner"))
}

// A few fixtures are in both of the test resource directories used below, with the same contents.
tasks.withType<Copy>().configureEach {
    if (name.endsWith("CopyResources")) duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}

kotlin {
    linuxX64 {
        val main = compilations["main"]
        val benchmark = compilations.create("benchmark") { associateWith(main) }
        binaries.executable("benchmark", listOf(NativeBuildType.RELEASE)) {
            compilation = benchmark
            entryPoint = "io.github.charlietap.chasm.native.benchmark.main"
        }
    }

    compilerOptions {
        optIn.add("io.github.charlietap.chasm.InternalChasmApi")
        optIn.add("kotlin.experimental.ExperimentalNativeApi")
        optIn.add("kotlinx.cinterop.ExperimentalForeignApi")
    }

    sourceSets {
        linuxX64Main {
            dependencies {
                api(projects.chasm)

                implementation(projects.ast)
                implementation(projects.cir)
                implementation(projects.compiler.backendX64)
                implementation(projects.compiler.frontend)
                implementation(projects.executor.callCore)
                implementation(projects.executor.instantiator)
                implementation(projects.host)
                implementation(projects.memory)
                implementation(projects.module)
                implementation(projects.runtime.core)
                implementation(projects.typeSystem)
                implementation(libs.result)
            }
        }

        named("linuxX64Benchmark") {
            dependencies {
                implementation(projects.ast)
                implementation(projects.chasm)
                implementation(projects.compiler.frontend)
                implementation(projects.config)
                implementation(projects.host)
                implementation(projects.runtime.value)
                implementation(libs.result)
                implementation(libs.kotlinx.io.core)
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
                implementation(projects.config)
                implementation(projects.decoder)
                implementation(projects.runtime.core)
                implementation(projects.typeSystem)
                implementation(projects.test.fixture.typeSystem)
                implementation(projects.runtime.address)
                implementation(projects.runtime.value)
                implementation(projects.validator)
                implementation(libs.kotlinx.io.core)
                implementation(libs.kotlinx.serialization)
                implementation(libs.kotlinx.test.resources)
                implementation(libs.sweet.lib)
            }
        }
    }
}
