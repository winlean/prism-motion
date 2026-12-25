plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.android.kmp.library)
}

kotlin {
    explicitApi()
    jvm {
        compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
    }
    android {
        namespace = "com.zxhhyj.prism.motion.compose"
        compileSdk = libs.versions.android.compile.sdk.get().toInt()
        minSdk = libs.versions.android.min.sdk.get().toInt()
        compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11) }
        withHostTestBuilder { sourceSetTreeName = "test" }
        optimization {
            consumerKeepRules.file("consumer-rules.pro")
            consumerKeepRules.publish = true
        }
    }
    sourceSets {
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
        jvmTest.dependencies {
            implementation(libs.kotlinx.coroutines.core)
        }
        getByName("androidHostTest").dependencies {
            implementation(libs.junit)
        }
        androidMain {
            kotlin.srcDir("src/jvmSharedMain/kotlin")
        }
        jvmMain {
            kotlin.srcDir("src/jvmSharedMain/kotlin")
        }
        commonMain.dependencies {
            api(projects.prismMotionCore)
            api(compose.runtime)
            api(compose.ui)
            api(compose.foundation)
            api(libs.kotlinx.coroutines.core)
        }
    }
}
