import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.compose.compiler)
}

kotlin {
    explicitApi()

    compilerOptions {
        jvmTarget = JvmTarget.JVM_11
    }
}

android {
    namespace = "com.zxhhyj.kap.compose"
    compileSdk = libs.versions.android.compile.sdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.android.min.sdk.get().toInt()
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    api(projects.kapAndroid)
    // Public composable signatures expose Modifier / ContentScale / State.
    // 公开 Composable 签名暴露 Modifier / ContentScale / State。
    api(libs.compose.runtime)
    api(libs.compose.ui.asProvider())
    implementation(libs.compose.foundation)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.compose.ui.tooling.preview)
    testImplementation(kotlin("test"))
    testImplementation(libs.junit)
}
