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
        // ML Kit 的 libmlkit_google_ocr_pipeline.so 是 10.5 MB 的 Stored（未压缩）条目，
        // 占整个安装包 67%。改成 legacy 打包方式让它走 deflate，压缩后约 4.2 MB，
        // 安装包直接小 6 MB 左右；代价是安装时系统会把它解到 /lib 下（占用磁盘不变）。
        jniLibs {
            useLegacyPackaging = true
        }
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}


dependencies {
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
}