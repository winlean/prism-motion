pluginManagement {
    repositories {
        val useGoogleMirror = providers.gradleProperty("useGoogleMavenMirror").orNull == "true" ||
            providers.environmentVariable("GITHUB_ACTIONS").orNull == "true"
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        if (useGoogleMirror) {
            maven("https://maven-central.storage-download.googleapis.com/maven2")
        }
        mavenCentral()
        gradlePluginPortal()
        maven("https://winlean.github.io/level") {
            content {
                includeGroup("com.zxhhyj")
                includeGroup("com.zxhhyj.level")
            }
        }
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        val useGoogleMirror = providers.gradleProperty("useGoogleMavenMirror").orNull == "true" ||
            providers.environmentVariable("GITHUB_ACTIONS").orNull == "true"
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        val strictRelease = providers.gradleProperty("releaseStrictDependencies").orNull == "true"
        providers.gradleProperty("dependencyRepositoryUrl").orNull?.let { repositoryUrl ->
            require(!repositoryUrl.contains('@')) { "Dependency repository URL must not embed credentials" }
            maven { url = uri(repositoryUrl) }
        }
        if (!strictRelease) mavenLocal()
        if (useGoogleMirror) {
            maven("https://maven-central.storage-download.googleapis.com/maven2")
        }
        mavenCentral()
        maven("https://winlean.github.io/level") {
            content {
                includeGroup("com.zxhhyj")
                includeGroup("com.zxhhyj.level")
            }
        }
    }
}

rootProject.name = "prism-motion"

// 本地开发默认使用仓库内 KAP/VAP 源码：新版引擎 API 尚未发布到 Central。
// Local development uses the vendored KAP/VAP sources by default: the new engine APIs are not published yet.
// 发布/验证已冻结的 Maven 依赖时传 -PprismUsePublishedSdk=true。
// Pass -PprismUsePublishedSdk=true when building against the frozen published Maven artifacts.
if (providers.gradleProperty("prismUsePublishedSdk").orNull != "true") {
    includeBuild("thirdparty/prism-sdk/kap")
    includeBuild("thirdparty/prism-sdk/vap")
}

enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")

include(
    ":prism-motion-core",
    ":prism-motion-compose",
    ":prism-motion-engine-kap",
    ":prism-motion-engine-vap",
    ":prism-motion-probe",
    ":prism-motion-cli",
    ":prism-motion-utils",
    ":prism-motion-format",
    ":prism-motion-ktx",
    ":prism-motion-vap",
    ":utils-jvm",
)
