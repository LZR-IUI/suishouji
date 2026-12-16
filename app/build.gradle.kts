plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val relCode = (project.findProperty("versionCode") as String?)?.toIntOrNull() ?: 1
val relName = (project.findProperty("versionName") as String?) ?: "1.0.0"

android {
    namespace = "com.iui.suishouji"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.iui.suishouji"
        minSdk = 26
        targetSdk = 34
        versionCode = relCode
        versionName = relName
        // ML Kit 的 .so 每个 ABI 都十几 MB，只留真机在用的 arm64，安装包能瘦一半多
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    val ksFile = rootProject.file("keystore/app.jks")

    signingConfigs {
        if (ksFile.exists()) {
            create("release") {
                storeFile = ksFile
                storePassword = "suishouji2026"
                keyAlias = "app"
                keyPassword = "suishouji2026"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            if (ksFile.exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        debug {
            applicationIdSuffix = ".debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        resources.excludes += setOf("META-INF/*.kotlin_module")
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
    // 本地离线语音识别：录音存下来之后自己在后台认字，不放声音也不联网
    implementation("com.alphacephei:vosk-android:0.3.47")
}