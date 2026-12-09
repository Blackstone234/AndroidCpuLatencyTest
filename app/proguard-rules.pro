# JNI：native 侧按名字查找 Java_com_example_cpulatency_MainActivity_*，
# 类名、方法名、字段名都不能被改。
-keep class com.example.cpulatency.MainActivity {
    native <methods>;
    <fields>;
}
-keepclasseswithmembernames class * {
    native <methods>;
}

# miuix-blur 的 AAR 没有带 proguard.txt（无 consumer rules），R8 无从判断
# 内部哪些符号不能动。发布版直接整包保留，用体积换确定性。
-keep class top.yukonga.miuix.** { *; }
-keepclassmembers class top.yukonga.miuix.** { *; }
-dontwarn top.yukonga.miuix.**
