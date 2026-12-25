plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    explicitApi()
    jvmToolchain(17)
}

dependencies {
    testImplementation(libs.zstd.jni)
    testImplementation(kotlin("test"))
    testImplementation(libs.junit)
}
