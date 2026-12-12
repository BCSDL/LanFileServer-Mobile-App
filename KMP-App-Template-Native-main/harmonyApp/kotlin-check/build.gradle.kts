plugins {
    kotlin("multiplatform") version "2.2.21-1.3.0"
    kotlin("plugin.serialization") version "2.2.21-1.3.0"
}

kotlin {
    ohosArm64 {
        binaries.sharedLib { baseName = "lanpolicy" }
    }
    jvm()
    sourceSets.commonMain {
        kotlin.srcDir("../../shared/src/commonMain/kotlin")
        kotlin.include("**/LanApiException.kt", "**/LanConnectionPolicy.kt", "**/LanModels.kt", "**/LanPairing.kt", "**/HarmonyProtocol.kt")
    }
    sourceSets.named("ohosArm64Main") {
        dependencies { implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.1-1.0.0") }
    }
    sourceSets.jvmMain.dependencies {
        implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    }
    sourceSets.jvmTest.dependencies {
        implementation(kotlin("test"))
    }
}
