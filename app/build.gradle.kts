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
        // 真机是 arm64，只打这一个 ABI，省掉无关 .so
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
        // 原生库走 deflate 压缩，安装时解到 /lib 下（占盘不变，包体更小）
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
}