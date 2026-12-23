import java.io.FileInputStream
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

// 支持正式发布签名配置（优先读取环境变量 SUJI_KEYSTORE_*，其次读取本地未入库的 keystore.properties）。
// 未配置时自动回退至与 v3.0.0–v3.2.2 一致的签名密钥，确保老用户原地覆盖升级 com.suji.notes 零数据丢失。
val keystoreProps = Properties().apply {
    val propsFile = rootProject.file("keystore.properties")
    if (propsFile.isFile) {
        FileInputStream(propsFile).use { load(it) }
    }
}
val releaseStorePath = System.getenv("SUJI_KEYSTORE_FILE")
    ?.takeIf { it.isNotBlank() }
    ?: keystoreProps.getProperty("storeFile")?.takeIf { it.isNotBlank() }
val releaseStorePassword = System.getenv("SUJI_KEYSTORE_PASSWORD")
    ?.takeIf { it.isNotBlank() }
    ?: keystoreProps.getProperty("storePassword")?.takeIf { it.isNotBlank() }
val releaseKeyAlias = System.getenv("SUJI_KEY_ALIAS")
    ?.takeIf { it.isNotBlank() }
    ?: keystoreProps.getProperty("keyAlias")?.takeIf { it.isNotBlank() }
val releaseKeyPassword = System.getenv("SUJI_KEY_PASSWORD")
    ?.takeIf { it.isNotBlank() }
    ?: keystoreProps.getProperty("keyPassword")?.takeIf { it.isNotBlank() }
val releaseStoreFile = releaseStorePath?.let { path ->
    val f = file(path)
    if (f.isFile) f else rootProject.file(path).takeIf { it.isFile }
}
val hasReleaseKeystore = releaseStoreFile != null &&
    !releaseStorePassword.isNullOrBlank() &&
    !releaseKeyAlias.isNullOrBlank() &&
    !releaseKeyPassword.isNullOrBlank()

android {
    namespace = "com.suji.notes"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.suji.notes"
        minSdk = 24
        targetSdk = 36
        versionCode = 5000001
        versionName = "5.0.1"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }

        vectorDrawables {
            useSupportLibrary = true
        }
    }

    signingConfigs {
        if (hasReleaseKeystore) {
            create("release") {
                storeFile = releaseStoreFile
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        debug {
            isDebuggable = true
            isMinifyEnabled = false
            manifestPlaceholders["usesCleartextTraffic"] = "true"
        }
        release {
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            manifestPlaceholders["usesCleartextTraffic"] = "false"
            signingConfig = if (hasReleaseKeystore) {
                signingConfigs.getByName("release")
            } else {
                // 沿用与 v3.2.2 一致的签名密钥，支持直接原地覆盖升级 com.suji.notes 且零数据丢失
                signingConfigs.getByName("debug")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
        freeCompilerArgs += listOf(
            "-opt-in=androidx.compose.material3.ExperimentalMaterial3Api",
            "-opt-in=androidx.compose.foundation.ExperimentalFoundationApi",
            "-opt-in=androidx.compose.foundation.layout.ExperimentalLayoutApi"
        )
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2025.04.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.animation:animation")

    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.core:core-splashscreen:1.0.1")
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.0")
    implementation("androidx.biometric:biometric:1.1.0")

    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    // 图片零拷贝本地加载 + Apple 相册级手势缩放灯箱
    implementation("io.coil-kt.coil3:coil-compose:3.1.0")
    implementation("me.saket.telephoto:zoomable-image-coil3:0.15.1")

    // GFM Markdown AST 解析 + 纯离线原生 LaTeX 数学公式排版
    implementation("org.commonmark:commonmark:0.24.0")
    implementation("org.commonmark:commonmark-ext-gfm-tables:0.24.0")
    implementation("org.commonmark:commonmark-ext-gfm-strikethrough:0.24.0")
    implementation("org.commonmark:commonmark-ext-task-list-items:0.24.0")
    implementation("ru.noties:jlatexmath-android:0.2.0")

    // Android 12+ GPU RenderEffect 真液态玻璃实时模糊
    implementation("dev.chrisbanes.haze:haze:1.5.2")

    // 按需离线高精度 RapidOCR 引擎运行时（模型文件约 20.5 MB 支持首次按需下载与随时删除）
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.22.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
}
