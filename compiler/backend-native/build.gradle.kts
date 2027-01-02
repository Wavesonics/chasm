import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.conventions.kmp)
    alias(libs.plugins.conventions.linting)
    alias(libs.plugins.conventions.publishing)
}

kotlin {
    // The foreign function API the tests call generated code through is newer than what the library targets.
    jvm {
        compilations.named("test") {
            compileTaskProvider.configure {
                compilerOptions {
                    jvmTarget = JvmTarget.JVM_25
                    freeCompilerArgs.add("-Xjdk-release=25")
                }
            }
        }
    }

    android {
        namespace = "io.github.charlietap.chasm.compiler.backend.machine"
    }

    compilerOptions {
        optIn.add("io.github.charlietap.chasm.InternalChasmApi")
    }

    sourceSets {
        commonMain {
            dependencies {
                api(projects.ast)
                api(projects.cir)
                api(projects.libs.parallel)

                implementation(projects.compiler.backendAnalysis)
                implementation(projects.gc)
                implementation(projects.runtime.encoding)
                implementation(projects.runtime.value)
                implementation(projects.typeSystem)
            }
        }

        jvmTest {
            dependencies {
                implementation(projects.compiler.frontend)
                implementation(projects.config)
                implementation(projects.decoder)
                implementation(projects.validator)
                implementation(libs.result)
            }
        }
    }
}

tasks.named<Test>("jvmTest") {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}

configure<PublishingConventionsExtension> {
    name = "backend-native"
    description = "A native machine code backend for the chasm compiler"
}
