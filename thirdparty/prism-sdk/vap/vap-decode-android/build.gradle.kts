import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.multiplatform.library)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    explicitApi()

    android {
        namespace = "com.zxhhyj.vap.decode.android"
        compileSdk = libs.versions.android.compile.sdk.get().toInt()
        minSdk = libs.versions.android.min.sdk.get().toInt()
        compilerOptions {
            jvmTarget = JvmTarget.JVM_11
            freeCompilerArgs.add("-opt-in=kotlin.concurrent.atomics.ExperimentalAtomicApi")
        }
    }

    sourceSets {
        androidMain.dependencies {
            api(projects.vapDecodeApi)
            implementation(projects.vapLog)
            implementation(projects.vapVkAndroid)
            implementation(libs.kotlinx.coroutines.android)
        }
    }
}
