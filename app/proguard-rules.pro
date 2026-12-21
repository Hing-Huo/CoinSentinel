-dontwarn okhttp3.**
-dontwarn okio.**
-keep class okhttp3.** { *; }
-keep class org.json.** { *; }

# 数据模型与枚举不能被混淆：RuleType.valueOf(name) 依赖原始枚举名，
# SharedPreferences 中持久化的 JSON 也引用这些类字段名。
-keep class com.coinsentinel.oss.data.** { *; }
-keep enum com.coinsentinel.oss.data.RuleType { *; }
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# kotlinx-coroutines：混淆后保留类名，避免调度器/异常处理在 release 下异常
-dontwarn kotlinx.coroutines.**
-keepnames class kotlinx.coroutines.** { *; }
