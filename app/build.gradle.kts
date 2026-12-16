import java.net.URL

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val relCode = (project.findProperty("versionCode") as String?)?.toIntOrNull() ?: 1
val relName = (project.findProperty("versionName") as String?) ?: "1.0.0"

/* 中文离线识别模型不进仓库：构建时下到 build 目录，再作为 assets 打进去 */
val asrDir = layout.buildDirectory.dir("asrAssets")
val fetchAsrModel = tasks.register("fetchAsrModel") {
    outputs.dir(asrDir.get().asFile.resolve("model"))
    doLast {
        val out = asrDir.get().asFile
        val target = File(out, "model")
        if (target.isDirectory && (target.list()?.isNotEmpty() == true)) return@doLast
        val work = File(temporaryDir, "cn")
        work.mkdirs()
        val zip = File(work, "model.zip")
        URL("https://alphacephei.com/vosk/models/vosk-model-small-cn-0.22.zip")
            .openStream().use { input -> zip.outputStream().use { out -> input.copyTo(out) } }
        project.copy {
            from(project.zipTree(zip))
            into(work)
        }
        val src = File(work, "vosk-model-small-cn-0.22")
        if (!src.isDirectory) throw GradleException("asr model unzip failed")
        if (target.exists()) target.deleteRecursively()
        src.copyRecursively(target, overwrite = true)
    }
}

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

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }

    sourceSets.getByName("main").assets.srcDir(asrDir)
}

tasks.configureEach {
    if (name.startsWith("merge") && name.endsWith("Assets")) dependsOn(fetchAsrModel)
}

dependencies {
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
    // 本地离线语音识别：录音存下来之后自己在后台认字，不放声音也不联网
    implementation("com.alphacephei:vosk-android:0.3.47")
}