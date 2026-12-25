import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    explicitApi()

    jvm {
        compilerOptions {
            jvmTarget = JvmTarget.JVM_11
        }
    }

    sourceSets {
        jvmTest.dependencies { implementation(kotlin("test")) }
        jvmMain.dependencies {
            api(projects.vapDecodeApi)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.bytedeco.ffmpeg.platform)
            implementation(libs.skiko.awt)
        }
    }
}
