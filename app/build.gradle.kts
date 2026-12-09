plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 现在：无 Secret，Gradle 自动生成 debug.keystore 出开发包。
// 以后：CI 注入 ANDROID_KEYSTORE_PATH / KEYSTORE_PASSWORD / KEY_ALIAS / KEY_PASSWORD
//       即自动切换为正式 jks 签名，不用改脚本（对应交接文档 10.2）。
val releaseKeystorePath = System.getenv("ANDROID_KEYSTORE_PATH")

android {
    namespace = "com.yisike.droidpost"
    compileSdk = 35

    signingConfigs {
        if (!releaseKeystorePath.isNullOrBlank()) {
            create("release") {
                storeFile = file(releaseKeystorePath)
                storePassword = System.getenv("KEYSTORE_PASSWORD") ?: ""
                keyAlias = System.getenv("KEY_ALIAS") ?: "device-server"
                keyPassword = System.getenv("KEY_PASSWORD") ?: ""
            }
        }
    }

    defaultConfig {
        applicationId = "com.yisike.droidpost"
        minSdk = 26
        // 适配 Android 11（API 30）：不启用 31+ 的行为约束。
        // minSdk 26 已覆盖 API 30，compileSdk 35 只用于编译，不影响安装。
        targetSdk = 30
        versionCode = 1
        versionName = "0.1.0-dev"
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            // 暂用自动生成的 debug keystore；正式 jks 到位后自动切到 release 配置
            signingConfig = if (releaseKeystorePath.isNullOrBlank())
                signingConfigs.getByName("debug")
            else
                signingConfigs.getByName("release")
            isMinifyEnabled = false
            isShrinkResources = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}

dependencies {
    // 阶段 0 只引入服务端最小依赖；Room / Compose / KSP 留到阶段 4 再加，减少首次构建失败点。
    implementation("io.ktor:ktor-server-cio:3.1.3")
    implementation("io.ktor:ktor-server-websockets:3.1.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.1")
}
