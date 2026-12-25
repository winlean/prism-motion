import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    application
    alias(libs.plugins.kotlin.jvm)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}
application {
    mainClass.set("com.kausio.prism.releaseconsumer.MainKt")
    applicationDefaultJvmArgs = listOf("-Djava.awt.headless=true")
}

val prismVersion = providers.gradleProperty("prismVersion").get()
dependencies {
    implementation("com.zxhhyj:prism-motion-core:$prismVersion")
    implementation("com.zxhhyj:prism-motion-compose:$prismVersion")
    implementation("com.zxhhyj:prism-motion-engine-kap:$prismVersion")
    implementation("com.zxhhyj:prism-motion-engine-vap:$prismVersion")
    implementation("com.zxhhyj:prism-motion-format:$prismVersion")
    implementation("com.zxhhyj:prism-motion-ktx:$prismVersion")
    implementation("com.zxhhyj:prism-motion-vap:$prismVersion")
    implementation("com.zxhhyj:prism-motion-probe:$prismVersion")
    implementation("com.zxhhyj:prism-motion-utils:$prismVersion")
}
