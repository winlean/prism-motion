# ServiceLoader 发现的引擎与渲染器 provider；R8 不能裁掉无参构造。
# Engine and renderer providers discovered via ServiceLoader; keep their no-arg constructors.
-keep class * implements com.zxhhyj.prism.motion.PrismMotionEngineFactory {
    <init>();
}
-keep class * implements com.zxhhyj.prism.motion.compose.PrismMotionRendererFactory {
    <init>();
}
