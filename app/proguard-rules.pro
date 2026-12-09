# 目前 release 没有打开 minify，这份规则是给"打开 R8 之后仍然能跑"准备的。
# 主要风险是 JNI：native 侧按名字找 Java_com_example_cpulatency_MainActivity_*，
# 类名和方法名都不能被改。
-keep class com.example.cpulatency.MainActivity {
    native <methods>;
    <fields>;
}
-keepclasseswithmembernames class * {
    native <methods>;
}
