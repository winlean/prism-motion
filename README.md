# Prism Motion

基于 Kotlin Multiplatform 的动画播放库：用单一的 `.prism` 容器同时承载 KAP 纹理数组动画与 VAP 视频动画，通过 Compose 入口播放，并提供统一的播放控制、资源缓存与完整性校验；配套的 CLI 负责打包、探测与检查。

- **一种资源，两种引擎。** 资源只接受 `.prism`；引擎由容器载荷决定，不按文件后缀猜测，显式指定错误引擎时明确失败，不做静默降级。
- **接入不需要初始化。** `prism-motion-compose` 内置应用级单例 Loader，运行时会发现 classpath 上的引擎 artifact，调用方不必编写 Application 引导、自建 Registry 或实现 Loader。
- **校验而不是假设。** 容器带 CRC32 与载荷 SHA-256；播放按 `offset` / `length` 区域直读原文件，不先提取临时 MP4 / KTX2。
- **同一套代码跨目标。** 契约、容器格式与探测逻辑位于 `commonMain`，JVM 与 Android 各自提供引擎实现，CLI 复用同一份代码在 Linux / Windows 上运行。

## 平台支持

| 平台 | KAP | VAP | 核心库 / CLI |
| --- | --- | --- | --- |
| Android | 支持 | 支持 | 支持 |
| JVM | 支持 | 支持 | 支持 |
| Linux x64 | 不支持 | 不支持 | 支持 |
| Windows x64 | 不支持 | 不支持 | 支持 |
| macOS x64 / arm64 | 不支持 | 不支持 | 部分支持 |
| OpenHarmony arm64 | 不支持 | 不支持 | 不支持 |
| WebAssembly | 不支持 | 不支持 | 不支持 |

### 引擎选择

| 引擎 | 适用场景 |
| --- | --- |
| KAP | 短小、循环的 UI 动效；KTX2 纹理数组，体积小、解码轻 |
| VAP | 长或复杂的透明视频动效；MP4/H.264，压缩率高、解码重 |

## 导入

发布坐标为 `com.zxhhyj`，发布版本取自 `v*` tag（本地构建回退 `0.0.0`）。先声明 CNB Maven 仓库：

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        maven("https://winlean.github.io/maven-repo")
        mavenCentral()
    }
}
```

模块与坐标（artifactId 由根 `build.gradle.kts` 的 `publishedArtifactId(path)` 生成，`:utils-jvm` 映射为 `prism-motion-native-loader`）：

| 模块 | artifactId | 用途 |
| --- | --- | --- |
| `:prism-motion-core` | `prism-motion-core` | 跨平台播放契约与引擎注册表 |
| `:prism-motion-compose` | `prism-motion-compose` | Compose 组件、Loader、播放状态、高层 `PrismMotion` 与应用级单例 |
| `:prism-motion-engine-kap` | `prism-motion-engine-kap` | KAP 引擎与渲染器 |
| `:prism-motion-engine-vap` | `prism-motion-engine-vap` | VAP 引擎与渲染器 |
| `:prism-motion-format` | `prism-motion-format` | MP4、KTX2 与 vapc 容器原语 |
| `:prism-motion-ktx` | `prism-motion-ktx` | KTX2 读写与像素格式识别 |
| `:prism-motion-vap` | `prism-motion-vap` | vapc 配置解析与序列化 |
| `:prism-motion-probe` | `prism-motion-probe` | 资源探测与完整性校验 |
| `:prism-motion-utils` | `prism-motion-utils` | 文件、进程与临时目录工具 |
| `:utils-jvm` | `prism-motion-native-loader` | JVM 原生库加载 |

变体坐标在 artifactId 之后追加 `-jvm` 或 `-android`（例如 `prism-motion-compose-jvm`、`prism-motion-engine-vap-android`）；KMP 根元数据使用表中 artifactId 原值。

声明依赖，`<version>` 使用 `v*` tag 去掉 `v` 前缀后的版本：

```kotlin
// app/build.gradle.kts
dependencies {
    implementation("com.zxhhyj:prism-motion-compose:<version>")
    implementation("com.zxhhyj:prism-motion-engine-kap:<version>")
    implementation("com.zxhhyj:prism-motion-engine-vap:<version>")
}
```

高层入口在 `prism-motion-compose`，KAP / VAP 各自通过独立引擎 artifact 加入 classpath，运行时按容器载荷自动选择。文档不写死版本号，可用版本见 [winlean/maven-repo](https://winlean.github.io/maven-repo) 与 [releases 页面](https://github.com/winlean/prism-motion/releases)；制品由 `main`（`0.1.0-SNAPSHOT`）及 `v<version>` 标签流水线发布。

引擎发现走 `ServiceLoader`；`prism-motion-compose` 的 AAR 带 consumer keep rules，保留引擎与渲染器 provider。Android release 构建如果对启动时延敏感，可以显式写 `engine = Kap` / `engine = Vap` 避开自动查找。自定义引擎实现 `PrismMotionEngineFactory`，提供公开无参 provider 并注册 `META-INF/services/com.zxhhyj.prism.motion.PrismMotionEngineFactory`；不指定 engine 时按 `priority` 和 `supports` 选择。

## 快速开始

依赖 `prism-motion-compose` 与引擎 artifact 后，导入 `com.zxhhyj.prism.motion` 下的高层函数即可播放，不需要任何初始化代码：

```kotlin
import com.zxhhyj.prism.motion.PrismMotion
import com.zxhhyj.prism.motion.PrismMotionRequest
import com.zxhhyj.prism.motion.PrismMotionSource

PrismMotion(
    request = PrismMotionRequest(
        source = PrismMotionSource.Asset("prism/hello.prism"),
        repeatCount = -1,
    ),
)
```

不指定 `engine` 时按容器载荷自动选；显式指定时用引擎 artifact 的 token，例如 `engine = Vap`（`Kap` 同理）。

需要播放控制或读取实际输出状态时，改用状态入口：

```kotlin
import com.zxhhyj.prism.motion.rememberPrismMotionState

val state = rememberPrismMotionState(request)
PrismMotion(state = state, modifier = Modifier.fillMaxWidth())

// state.play() / state.pause() / state.seekTo(0f)
// state.status / state.progress（0 到 1）/ state.hasOutput
```

同一个展示位置二选一，不要为它同时创建两份状态。Android 必须原样打包 `.prism` 资产，供播放器按文件区域读取：

```kotlin
android {
    androidResources { noCompress += "prism" }
}
```

可以在明确的请求上主动预加载，它与高层展示复用同一个 Loader：

```kotlin
import com.zxhhyj.prism.motion.SingletonPrismMotionLoader

scope.launch {
    val result = SingletonPrismMotionLoader.get(context).preload(request)
}
```

预加载只表示资产已准备，不代表当前输出已经上屏。Android 需要独立输出层时使用带 `output` 的重载，切换宿主时可以保留同一个状态：

```kotlin
PrismMotion(state = state, output = PrismMotionOutput.SurfaceView)
```

使用约束：

- 只依赖 `prism-motion-compose` 且 classpath 上没有引擎 artifact 时，低层入口会明确报错；此时需要显式传入 `loader` 或在根组合提供 `LocalPrismMotionLoader`。
- 两个包中的同名函数不要同时无别名导入。
- JVM 侧加载来源使用 `PrismMotionSource.File`，Android 侧使用 `PrismMotionSource.Asset`。
- `repeatCount` 表示额外播放次数，`0` 播放一次、`-1` 无限循环；`autoPlay = false` 只准备首帧。
- `PrismMotionOutput.SurfaceView` 走独立 Surface（当前由 KAP 提供），`Detached` 保留租约但不建输出，`External` 尚未实现。
- Android 首次创建单例时注册 `ComponentCallbacks2`，`onLowMemory` 与 trim 等级 `5` / `10` / `15` 或 ≥ `60` 触发 `clearMemory()`；UI 隐藏与后台等级不清缓存。
- Loader 默认上限 `64 MiB`、`16` 个条目、`4` 个闲置播放器与 `2` 个并行准备；`memoryCachePolicy`、`memoryCacheKey`、`sourceVersion` 控制读写。

## 构建与测试

发布版本由 `v*` tag 决定，Android `versionCode` 由版本号推导；本地构建回退 `0.0.0`。以下命令均在仓库根目录执行，`checkAll` 是 `.cnb.yml` 里 push 与 pull request 共用的验证入口：

```sh
./gradlew checkAll
```

`checkAll` 覆盖核心模块的 JVM 测试、Android 宿主测试与 Android 产物构建。按模块单独跑测试：

```sh
./gradlew :prism-motion-core:jvmTest :prism-motion-probe:jvmTest
./gradlew :prism-motion-compose:jvmTest :prism-motion-compose:testAndroidHostTest
./gradlew :prism-motion-engine-kap:jvmTest :prism-motion-engine-vap:jvmTest
```

仓库内的 KAP / VAP 源码快照单独验证（与 `.cnb/steps/check.yml` 一致）：

```sh
node thirdparty/prism-sdk/verify_snapshot.mjs
./gradlew -p thirdparty/prism-sdk/kap :kap-core:test :kap-android:testDebugUnitTest :kap-compose:testDebugUnitTest
./gradlew -p thirdparty/prism-sdk/vap :vap-core:jvmTest :vap-decode-api:jvmTest :vap-decode-jvm:jvmTest :vap-compose:jvmTest
```

构建原生 CLI，并准备 JVM 播放所需的第三方原生库：

```sh
./.cnb/scripts/build-thirdparty.sh linux-x86_64
./gradlew nativeCli
```

演示素材用 `./gradlew :prism-motion-cli:generateDemoAssets` 生成，生成器不会覆盖同名资源。

本地开发默认 `includeBuild` 仓库内的 KAP / VAP 源码，因为新版引擎 API 尚未发布；只有验证已冻结的 Maven 制品时才加 `-PprismUsePublishedSdk=true`。发布侧入口是 `stagePrismPublications`（本地暂存，需 `-PstagingRepository`）与 `publishReleaseArtifacts`（需 `-PpublishRepoUrl`）。

## 许可证

本项目基于 [MIT 许可证](<LICENSE>)。
