# libsignal：全程通过 JNI 调用，类名/方法名必须保留
-keep class org.signal.libsignal.** { *; }
-keepclasseswithmembernames class * { native <methods>; }
-dontwarn org.signal.libsignal.**

# Kotlin 协程 / Compose 由各自 consumer rules 覆盖，这里只兜底反射入口
-keep class kotlin.Metadata { *; }
-keepclassmembers class kotlin.Metadata { public <methods>; }

# JSON
-keep class org.json.** { *; }

# 保留崩溃栈可读
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# ZXing：扫描界面通过反射/清单实例化
-keep class com.google.zxing.** { *; }
-keep class com.journeyapps.barcodescanner.** { *; }
-dontwarn com.google.zxing.**

# Paho MQTT
-keep class org.eclipse.paho.** { *; }
-dontwarn org.eclipse.paho.**
