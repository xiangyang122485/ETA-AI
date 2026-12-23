# Rhino 引擎内部大量使用反射与 Class.forName；release 的 R8 必须整体保留，
# 否则脚本会以「值无效」而不是「类找不到」的形式失败。
-keep class org.mozilla.javascript.** { *; }
-dontwarn org.mozilla.javascript.**
-dontwarn javax.script.**

# DexMaker 在 javaSubclass 里按名字生成/加载子类。
-keep class com.linkedin.dexmaker.** { *; }
-dontwarn com.linkedin.dexmaker.**

-keep class io.github.rhinobridge.** { *; }
-keep class * extends org.mozilla.javascript.BaseFunction {
    public <methods>;
}
