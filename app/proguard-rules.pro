# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# If your project uses WebView with JS, uncomment the following
# and specify the fully qualified class name to the JavaScript interface
# class:
#-keepclassmembers class fqcn.of.javascript.interface.for.webview {
#   public *;
#}

# Uncomment this to preserve the line number information for
# debugging stack traces.
#-keepattributes SourceFile,LineNumberTable

# If you keep the line number information, uncomment this to
# hide the original source file name.
#-renamesourcefileattribute SourceFile

# libxposed 通过 META-INF/xposed/java_init.list 中的类名字符串加载模块入口；
# 允许入口类混淆时，需要同步改写 java_init.list，避免 release 裁剪后模块失效。
-dontwarn io.github.libxposed.annotation.**
-adaptresourcefilecontents META-INF/xposed/java_init.list
-keep,allowoptimization,allowobfuscation class io.github.mangi.eta.ModuleMain {
    public <init>();
}

# R8 默认规则已覆盖 Compose 运行时；Miuix 图标是普通 Kotlin 代码，允许 R8 裁掉未使用图标。
# -dontwarn 仅抑制 KMP 依赖在 Android 侧可能出现的可选平台 warning，不阻止裁剪。
-dontwarn top.yukonga.miuix.**

# libxposed service 通过静态调用和 manifest provider 接入，交给 R8/Android 默认规则保留可达代码。
-dontwarn io.github.libxposed.service.**

# 配置 key 是字符串常量并通过静态调用访问，不需要保留类名或成员名。

# ── Release 日志策略 ────────────────────────────────────────────────────────
# 仅删除 Eta 自有代码中的 Android VERBOSE/DEBUG 调用；INFO/WARN/ERROR 必须保留，
# 第三方依赖的日志策略由依赖自身决定。
-maximumremovedandroidloglevel 3 class io.github.mangi.eta.** { *; }

# XposedModule.log 不是 android.util.Log，R8 无法通过上面的规则识别。
# debug supplier 是纯观察 API；禁止在 supplier 内执行任何业务副作用。
-assumenosideeffects interface io.github.mangi.eta.core.AgentLogger {
    public abstract void debug(kotlin.jvm.functions.Function0);
}
-assumenosideeffects class io.github.mangi.eta.core.AndroidAgentLogger {
    public void debug(kotlin.jvm.functions.Function0);
}
-assumenosideeffects class io.github.mangi.eta.core.ModuleLogger {
    public void debug(kotlin.jvm.functions.Function0);
}

# ── 序列化与网络依赖 ─────────────────────────────────────────────────────────
# DataStore、kotlinx.serialization、OkHttp 与 Okio 均自带精确的 consumer rules；
# 不在 App 层重复保留整个类或包，避免阻断裁剪、内联和混淆。
# Nimbus 内嵌 Gson 携带此 CLASS 级静态检查注解，运行时不依赖它。
-dontwarn com.google.errorprone.annotations.CanIgnoreReturnValue

# 保留源码与行号属性，便于使用 release mapping 还原线上堆栈。
-keepattributes SourceFile,LineNumberTable

# app_process 通过固定类名启动受控的一方应用与虚拟屏操作入口。
-keep class io.github.mangi.eta.agent.phone.PhoneCommandMain {
    public static void main(java.lang.String[]);
}
-keep class io.github.mangi.eta.agent.virtualdisplay.VirtualDisplayCommandMain {
    public static void main(java.lang.String[]);
}

# 同上：adb shell 身份起的虚拟屏持有者也是按固定类名 app_process，被裁掉就只剩建不出屏的静默失败。
-keep class io.github.mangi.eta.agent.display.AdbDisplayHost {
    public static void main(java.lang.String[]);
}

# 静音看门狗是持有者再 fork 的第二个 app_process，类名只以字符串出现；R8 改掉名字后
# 子进程会 ClassNotFoundException 直接 abort（2026-11-23 release 实测）。
-keep class io.github.mangi.eta.agent.display.VdAudioWatchdogWorker {
    public static void main(java.lang.String[]);
}

# JSch 以配置字符串反射加载 com.jcraft.jsch.jce.* 等加密实现，R8 看不到引用会把它们整包删掉，
# release 包随后在连接时抛 ClassNotFoundException（usage.txt 里曾一次删掉 76 个 jce 类）。
-keep class com.jcraft.jsch.** { *; }
# 整个 jsch 包一起保留后，里面可选的 Pageant(JNA)/log4j/slf4j/jgss/junixsocket 集成在 Android 上
# 并不存在；运行期用不到它们，缺类只需免警告，否则 R8 会因 missing class 直接失败。
-dontwarn com.sun.jna.**
-dontwarn org.apache.logging.log4j.**
-dontwarn org.slf4j.**
-dontwarn org.ietf.jgss.**
-dontwarn org.newsclub.net.unix.**

# sherpa-onnx 的 JNI 用 GetObjectField 按字段名取配置对象（fid 查不到会直接 abort，
# Kotlin try/catch 接不住）；本地包内 AAR 的 proguard.txt 是空的，必须自行整体保留。
-keep class com.k2fsa.sherpa.onnx.** { *; }
