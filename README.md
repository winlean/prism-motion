# Prism Motion

基于 Kotlin Multiplatform 的动画播放库：使用单一的 `.prism` 容器承载 **KAP** 纹理数组动画与 **VAP** 透明视频动画，通过 Compose 入口在 Android / JVM 上播放，内置应用级单例 Loader、`ServiceLoader` 引擎自动发现与 CRC32 / SHA-256 完整性校验；核心探测与 CLI 额外支持 Linux / Windows。

## 示例

无需初始化引导，不指定 `engine` 时按 `.prism` 载荷自动匹配引擎：

```kotlin
PrismMotion(
    request = PrismMotionRequest(
        source = PrismMotionSource.Asset("prism/hello.prism"), // JVM 端用 PrismMotionSource.File
        repeatCount = -1,
    ),
)
```

需要控制进度或显式指定引擎（`Kap` / `Vap`）时使用 `rememberPrismMotionState`：

```kotlin
val state = rememberPrismMotionState(
    request = PrismMotionRequest(
        source = PrismMotionSource.Asset("prism/banner.prism"),
        engine = Vap,
    ),
)

PrismMotion(state = state, modifier = Modifier.fillMaxWidth())
// state.play() / state.pause() / state.seekTo(0f)
// state.status / state.progress / state.hasOutput
```

主动预加载或使用独立 `SurfaceView` 输出层（目前由 KAP 提供）：

```kotlin
SingletonPrismMotionLoader.get(context).preload(request)
PrismMotion(state = state, output = PrismMotionOutput.SurfaceView)
```

## 接入

快照版本从 https://winlean.github.io/maven-repo 获取，正式版本见 [Releases](https://github.com/winlean/prism-motion/releases)：

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        maven("https://winlean.github.io/maven-repo")
        mavenCentral()
    }
}
```

```kotlin
// build.gradle.kts
val prismVersion = "0.1.0-SNAPSHOT"

dependencies {
    implementation("com.zxhhyj:prism-motion-compose:$prismVersion")
    implementation("com.zxhhyj:prism-motion-engine-kap:$prismVersion")
    implementation("com.zxhhyj:prism-motion-engine-vap:$prismVersion")
}

// Android 必须原样打包 .prism 资产，供播放器直接按文件区域读取
android {
    androidResources {
        noCompress += "prism"
    }
}
```

> [!TIP]
> - **KAP** 适合短小循环的 UI 动效（KTX2 纹理数组，解码轻）；**VAP** 适合长或复杂的透明视频动效（MP4/H.264，压缩率高）。
> - Android release 对启动耗时敏感时，建议显式传入 `engine = Kap` / `Vap` 跳过 `ServiceLoader` 扫描；自定义引擎实现 `PrismMotionEngineFactory` 并注册 `META-INF/services/com.zxhhyj.prism.motion.PrismMotionEngineFactory`。

## 模块与源码

| 制品坐标（`com.zxhhyj:*`） | 用途 | 源码 |
| :--- | :--- | :--- |
| `prism-motion-compose` | Compose 组件、单例 Loader 与播放状态 | [PrismMotion.kt](prism-motion-compose/src/commonMain/kotlin/com/zxhhyj/prism/motion/PrismMotion.kt) / [PrismMotionState.kt](prism-motion-compose/src/commonMain/kotlin/com/zxhhyj/prism/motion/compose/PrismMotionState.kt) |
| `prism-motion-engine-kap` | KAP 引擎与渲染器 | — |
| `prism-motion-engine-vap` | VAP 引擎与渲染器 | — |
| `prism-motion-core` | 跨平台契约与引擎注册表 | [PrismMotion.kt](prism-motion-core/src/commonMain/kotlin/com/zxhhyj/prism/motion/PrismMotion.kt) |
| `prism-motion-probe` | `.prism` 探测与 CRC32 / SHA-256 校验 | — |

## 许可证

基于 [MIT License](LICENSE) 开源。
