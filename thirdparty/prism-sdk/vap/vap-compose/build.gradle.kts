import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.multiplatform.library)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.compose.compiler)
}

kotlin {
    explicitApi()
    jvm()

    android {
        namespace = "com.zxhhyj.vap.compose"
        compileSdk = libs.versions.android.compile.sdk.get().toInt()
        minSdk = libs.versions.android.min.sdk.get().toInt()
        compilerOptions {
            jvmTarget = JvmTarget.JVM_11
        }
    }

    sourceSets {
        commonTest.dependencies { implementation(kotlin("test")) }
        commonMain.dependencies {
            api(projects.vapDecodeApi)
            implementation(projects.vapLog)
            implementation(libs.compose.runtime)
            implementation(libs.compose.foundation)
            implementation(libs.compose.material)
            implementation(libs.compose.ui.asProvider())
            implementation(libs.compose.animation)
            implementation(libs.kotlinx.coroutines.core)
        }
        androidMain.dependencies {
            implementation(projects.vapDecodeAndroid)
            implementation(libs.compose.ui.tooling.preview)
            implementation(libs.androidx.startup.runtime)
        }
        jvmMain.dependencies {
            implementation(projects.vapDecodeJvm)
        }
    }
}
