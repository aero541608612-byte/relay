import java.io.FileInputStream
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) FileInputStream(f).use { load(it) }
}
val hasKeystore = !keystoreProps.getProperty("storeFile").isNullOrBlank()

android {
    namespace = "dev.lcs.msg"
    compileSdk = 34

    defaultConfig {
        applicationId = (project.findProperty("appId") as String?) ?: "dev.lcs.msg"
        minSdk = 26
        targetSdk = 34
        versionCode = 207
        versionName = "0.20.7"
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    signingConfigs {
        create("release") {
            if (hasKeystore) {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile")!!)
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            if (hasKeystore) signingConfig = signingConfigs.getByName("release")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    packaging {
        jniLibs {
            // 只保留实际使用的 native 库，剔除测试版
            excludes += setOf("**/libsignal_jni_testing.so")
            // 压缩 native 库（否则 70 MB 原样进包）；安装时解压到 lib 目录
            useLegacyPackaging = true
        }
        resources {
            // libsignal 的 JVM 包把 macOS / Windows 桌面版 native 库一并带了进来，
            // 对 Android 完全无用，却占掉约 41 MB（压缩后）。全部剔除。
            excludes += setOf("*.dylib", "*.dll", "**/*.dylib", "**/*.dll")
            excludes += setOf(
                "META-INF/*.md",
                "META-INF/*.kotlin_module",
                "META-INF/AL2.0",
                "META-INF/LGPL2.1",
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
            )
        }
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.06.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.9.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.2")
    implementation("androidx.lifecycle:lifecycle-service:2.8.2")
    implementation("androidx.core:core-ktx:1.13.1")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // MQTT 备用通道
    implementation("org.eclipse.paho:org.eclipse.paho.client.mqttv3:1.2.5")

    // 二维码生成 + 扫描（内嵌扫描界面，不走 Google Play Services）
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")

    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.0.4")

    // Signal 协议：X3DH(PQXDH) + Double Ratchet，AGPLv3
    implementation("org.signal:libsignal-android:0.86.5")
}
