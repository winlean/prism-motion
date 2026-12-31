import com.zxhhyj.level.rules.coroutines.NoGlobalScopeRule
import com.zxhhyj.level.rules.coroutines.NoSwallowCancellationRule
import com.zxhhyj.level.rules.coroutines.NonCancellableCleanupRule
import com.zxhhyj.level.rules.safety.NoCatchThrowableRule
import com.zxhhyj.level.rules.safety.NoDivByZeroRule
import com.zxhhyj.level.rules.safety.RequireAndCheckRule
import com.zxhhyj.level.gradle.LevelExtension
import com.vanniktech.maven.publish.DeploymentValidation
import com.vanniktech.maven.publish.JavadocJar
import com.vanniktech.maven.publish.KotlinMultiplatform
import com.vanniktech.maven.publish.MavenPublishBaseExtension
import com.vanniktech.maven.publish.SourcesJar
import org.gradle.api.publish.PublishingExtension
import java.io.File

// Prism Motion：统一动画门面，VAP / KAP 作为引擎实现。
//
// 所有插件在根项目声明一次并 apply false：AGP 模块与 Kotlin/Native 目标需要在
// 同一个插件 classloader 下解析，否则 K/N 的 build service 会在兄弟项目间冲突。
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.android.kmp.library) apply false
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.compose.multiplatform) apply false
    alias(libs.plugins.maven.publish) apply false
    alias(libs.plugins.level) apply false
}

subprojects {
    val attachLevel: () -> Unit = {
        if (!plugins.hasPlugin("com.zxhhyj.level")) {
            apply(plugin = "com.zxhhyj.level")
            dependencies {
                add("levelImplementation", libs.level.rule.noSwallowCancellation)
                add("levelImplementation", libs.level.rule.noGlobalScope)
                add("levelImplementation", libs.level.rule.nonCancellableCleanup)
                add("levelImplementation", libs.level.rule.noCatchThrowable)
                add("levelImplementation", libs.level.rule.noDivByZero)
                add("levelImplementation", libs.level.rule.requireAndCheck)
            }

            extensions.configure<LevelExtension>("level") {
                rules {
                    enable(NoSwallowCancellationRule.noSwallowCancellation)
                    enable(NoGlobalScopeRule.noGlobalScope)
                    enable(NonCancellableCleanupRule.nonCancellableCleanup)
                    enable(NoCatchThrowableRule.noCatchThrowable)
                    enable(NoDivByZeroRule.noDivByZero)
                    enable(RequireAndCheckRule.requireAndCheck)
                }
            }
        }
    }
    plugins.withId("org.jetbrains.kotlin.multiplatform") { attachLevel() }
    plugins.withId("org.jetbrains.kotlin.jvm") { attachLevel() }
    plugins.withId("org.jetbrains.kotlin.android") { attachLevel() }
}

val semVerPattern = Regex("(?:0|[1-9][0-9]*)\\.(?:0|[1-9][0-9]*)\\.(?:0|[1-9][0-9]*)(?:-(?:alpha|beta|rc)\\.[1-9][0-9]*)?")

// 发布版本取 tag；本地构建回退到 0.0.0，不再把发布号写进 gradle.properties。
// Release version comes from the tag; local builds fall back to 0.0.0.
fun releaseVersionFromTag(): String? =
    providers.gradleProperty("releaseVersion").orNull
        ?: providers.environmentVariable("GITHUB_REF_NAME").orNull
            ?.takeIf { providers.environmentVariable("GITHUB_REF_TYPE").orNull == "tag" && it.startsWith("v") }
            ?.removePrefix("v")
        ?: providers.environmentVariable("CNB_BRANCH").orNull
            ?.takeIf {
                providers.environmentVariable("CNB_IS_TAG").orNull == "true" && it.startsWith("v")
            }
            ?.removePrefix("v")

val prismVersionName = releaseVersionFromTag() ?: "0.0.0"
require(semVerPattern.matches(prismVersionName)) {
    "version must use MAJOR.MINOR.PATCH with optional -alpha.N/-beta.N/-rc.N: $prismVersionName"
}

fun versionCodeOf(version: String): Int {
    val match = Regex("^(\\d+)\\.(\\d+)\\.(\\d+)(?:-(alpha|beta|rc)\\.(\\d+))?$").matchEntire(version)
        ?: error("Cannot derive versionCode from $version")
    val major = match.groupValues[1].toInt()
    val minor = match.groupValues[2].toInt()
    val patch = match.groupValues[3].toInt()
    val stage = when {
        match.groupValues[4] == "alpha" -> 1
        match.groupValues[4] == "beta" -> 2
        match.groupValues[4] == "rc" -> 3
        else -> 4
    }
    val pre = match.groupValues[5].takeIf { it.isNotEmpty() }?.toInt() ?: 0
    val code = major * 100_000_000 + minor * 1_000_000 + patch * 10_000 + stage * 100 + pre
    require(code in 1..2_100_000_000) { "Derived versionCode out of range: $code" }
    return code
}

val prismVersionCode = versionCodeOf(prismVersionName)

group = "com.zxhhyj"
version = prismVersionName
subprojects {
    group = rootProject.group
    version = rootProject.version
}
extra["prismVersionName"] = prismVersionName
extra["prismVersionCode"] = prismVersionCode

val publishedLibraries = mapOf(
    ":prism-motion-format" to "MP4, KTX2 and VAP container primitives for Prism Motion.",
    ":prism-motion-core" to "Multiplatform animation contracts and engine registry for Prism Motion.",
    ":prism-motion-compose" to "Compose Multiplatform animation components for Prism Motion.",
    ":prism-motion-engine-kap" to "KAP animation engine integration for Prism Motion.",
    ":prism-motion-engine-vap" to "VAP animation engine integration for Prism Motion.",
    ":prism-motion-ktx" to "Multiplatform KTX2 container support for Prism Motion.",
    ":prism-motion-vap" to "Multiplatform VAP container support for Prism Motion.",
    ":prism-motion-probe" to "Multiplatform animation inspection for Prism Motion.",
    ":prism-motion-utils" to "Multiplatform file and process utilities for Prism Motion.",
    ":utils-jvm" to "JVM native-library loading utilities for Prism Motion.",
)
// 自建仓库发布：传入 -PpublishRepoUrl 或 ORG_GRADLE_PROJECT_publishRepoUrl 时发布到自己的 Maven 仓库（不签名，不走 Central）。
val publishRepoUrl: String? = providers.gradleProperty("publishRepoUrl").orNull
val publishUsername: String? = providers.gradleProperty("publishUsername").orNull
val publishPassword: String? = providers.gradleProperty("publishPassword").orNull

val stagingRepository = providers.gradleProperty("stagingRepository").orNull?.let { path ->
    val directory = file(path)
    require(File(path).isAbsolute) { "stagingRepository must be an absolute OS-temporary path" }
    val temporaryRoot = File(
        providers.environmentVariable("TMPDIR")
            .orElse(providers.environmentVariable("TEMP"))
            .orElse(providers.environmentVariable("TMP"))
            .getOrElse(System.getProperty("java.io.tmpdir")),
    ).canonicalFile.toPath()
    val target = directory.canonicalFile.toPath()
    require(target != temporaryRoot && target.startsWith(temporaryRoot)) {
        "stagingRepository must be an isolated directory under $temporaryRoot"
    }
    require(!target.startsWith(rootDir.canonicalFile.toPath())) {
        "stagingRepository must not be inside the project"
    }
    target.toFile()
}
val skipSigning = providers.gradleProperty("skipSigning").map { it.toBooleanStrict() }.getOrElse(false)
val runningInCi = listOf("CI", "GITHUB_ACTIONS").any { name ->
    providers.environmentVariable(name).orNull?.let {
        it.isNotBlank() && !it.equals("false", ignoreCase = true) && it != "0"
    } ?: false
}
require(!skipSigning || (stagingRepository != null && !runningInCi)) {
    "skipSigning=true is allowed only for local stagingRepository validation outside CI"
}

// 本地暂存不注册 Central 服务或任务，避免验证命令触发远程上传。 / Local staging registers no Central service or tasks, preventing remote uploads during validation.
val stagePrismPublications = tasks.register("stagePrismPublications") {
    group = "publishing"
    description = "Publishes every Prism library to the isolated stagingRepository directory."
    doFirst {
        require(stagingRepository != null) { "Provide -PstagingRepository=<absolute OS-temporary directory>" }
    }
}
// CI 与本地共用的入口：跑完核心模块的 JVM 测试、Android 宿主测试与产物构建。
// Shared pipeline and local verification: JVM tests, Android host tests and Android artifacts.
tasks.register("checkAll") {
    group = "verification"
    description = "Runs the JVM tests, Android host tests and Android artifacts for the core modules."
    dependsOn(
        ":prism-motion-core:jvmTest",
        ":prism-motion-core:assembleAndroidMain",
        ":prism-motion-compose:jvmTest",
        ":prism-motion-compose:testAndroidHostTest",
        ":prism-motion-compose:assembleAndroidMain",
        ":prism-motion-format:jvmTest",
        ":prism-motion-ktx:jvmTest",
        ":prism-motion-probe:jvmTest",
        ":prism-motion-engine-kap:jvmTest",
        ":prism-motion-engine-kap:assembleAndroidMain",
        ":prism-motion-engine-vap:jvmTest",
        ":prism-motion-engine-vap:assembleAndroidMain",
    )
}

// Only the JVM, KMP root and Android publications are released; native klibs stay out.
val androidPublished = setOf(
    ":prism-motion-core", ":prism-motion-compose", ":prism-motion-format",
    ":prism-motion-ktx", ":prism-motion-engine-kap", ":prism-motion-engine-vap", ":prism-motion-vap",
)
fun publishedArtifactId(path: String) = when (path) {
    ":utils-jvm" -> "prism-motion-native-loader"
    else -> path.removePrefix(":")
}
fun releaseTasks(repository: String) = publishedLibraries.keys.flatMap { path ->
    listOf(
        "$path:publishJvmPublicationTo${repository}Repository",
        "$path:publishKotlinMultiplatformPublicationTo${repository}Repository",
    ) + if (path in androidPublished) listOf("$path:publishAndroidPublicationTo${repository}Repository") else emptyList()
}

require(stagingRepository == null || publishRepoUrl == null) { "Choose local staging or a remote publication repository, not both." }
if (stagingRepository != null) {
    val expectedArtifacts = publishedLibraries.keys.flatMap { path ->
        val artifact = publishedArtifactId(path)
        listOf(artifact, "$artifact-jvm") + if (path in androidPublished) listOf("$artifact-android") else emptyList()
    }.toSet()
    val releaseRepository = stagingRepository
    val releaseVersion = prismVersionName
    tasks.register("stageReleaseArtifacts") {
        group = "publishing"
        description = "Stages exactly the Maven publications intended for release."
        dependsOn(releaseTasks("Staging"))
        doLast {
            val groupDirectory = releaseRepository.resolve("com/zxhhyj")
            val actualArtifacts = groupDirectory.listFiles().orEmpty().filter { artifact ->
                val versionDir = artifact.resolve(releaseVersion)
                versionDir.resolve("${artifact.name}-$releaseVersion.pom").let { it.isFile && it.length() > 0 }
            }.map { it.name }.toSet()
            check(actualArtifacts == expectedArtifacts) { "Unexpected staged Prism artifacts: $actualArtifacts; expected $expectedArtifacts" }
            logger.lifecycle("Verified ${actualArtifacts.size} Prism Maven coordinates")
        }
    }
}
if (publishRepoUrl != null) {
    tasks.register("publishReleaseArtifacts") {
        group = "publishing"
        description = "Publishes every Prism library to the configured repository."
        dependsOn(releaseTasks("Zxhhyj"))
    }
}

subprojects {
    val libraryDescription = publishedLibraries[path] ?: return@subprojects
    val libraryArtifactId = publishedArtifactId(path)
    val libraryGroup = group.toString()
    val libraryVersion = version.toString()
    val libraryPath = path
    pluginManager.apply("com.vanniktech.maven.publish.base")
    pluginManager.withPlugin("org.jetbrains.kotlin.multiplatform") {
        extensions.configure<MavenPublishBaseExtension> {
            coordinates(
                groupId = libraryGroup,
                artifactId = libraryArtifactId,
                version = libraryVersion,
            )
            configure(
                KotlinMultiplatform(
                    javadocJar = JavadocJar.Empty(),
                    sourcesJar = SourcesJar.Sources(),
                    // 发布 Android 变体：hanna 等 Android 消费方需要 AAR（含 KAP/VAP 引擎与原生库）
                    androidVariantsToPublish = listOf("release"),
                ),
            )
            if (stagingRepository == null && publishRepoUrl == null) {
                publishToMavenCentral(
                    automaticRelease = false,
                    validateDeployment = DeploymentValidation.PUBLISHED,
                )
            }
            if (!skipSigning && publishRepoUrl == null) {
                signAllPublications()
            }
            pom {
                name.set(libraryArtifactId)
                description.set(libraryDescription)
                inceptionYear.set("2026")
                url.set("https://github.com/winlean/prism-motion")
                licenses {
                    license {
                        name.set("MIT License")
                        url.set("https://opensource.org/licenses/MIT")
                    }
                }
                developers {
                    developer {
                        id.set("zxhhyj")
                        name.set("zxhhyj")
                    }
                }
                scm {
                    url.set("https://github.com/winlean/prism-motion")
                    connection.set("scm:git:https://github.com/winlean/prism-motion.git")
                    developerConnection.set("scm:git:ssh://git@github.com/winlean/prism-motion.git")
                }
            }
        }
    }
    if (publishRepoUrl != null) {
        extensions.configure<PublishingExtension> {
            repositories.maven {
                name = "zxhhyj"
                url = uri(publishRepoUrl)
                isAllowInsecureProtocol = publishRepoUrl.startsWith("http://")
                credentials {
                    username = publishUsername
                    password = publishPassword
                }
            }
        }
    }
    if (stagingRepository != null) {
        extensions.configure<PublishingExtension> {
            repositories.maven {
                name = "staging"
                url = stagingRepository.toURI()
            }
        }
        stagePrismPublications.configure {
            dependsOn("$libraryPath:publishAllPublicationsToStagingRepository")
        }
    }
}

tasks.register("nativeCli") {
    group = "build"
    description = "构建并内嵌工具的原生 CLI（当前平台）"
    dependsOn(":prism-motion-cli:embedTools")
}