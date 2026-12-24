import java.io.File

plugins {
    id("com.android.application") version "8.11.1"
    id("org.jetbrains.kotlin.android") version "2.2.20"
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.20"
}

android {
    namespace = "dev.mobileagent"
    compileSdk = 35
    ndkVersion = "27.2.12479018"

    defaultConfig {
        applicationId = "dev.suyori"
        minSdk = 26
        targetSdk = 35
        // 仅打包有 Rust 核心的架构，避免 32 位设备安装后缺少动态库。
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        versionCode = 19
        versionName = "0.1.0"
    }
    signingConfigs {
        getByName("debug") {
            // 优先使用宿主机或容器秘密挂载的固定调试签名，避免清理缓存或换机后无法覆盖安装。
            val custom = System.getenv("ANDROID_DEBUG_KEYSTORE")?.takeIf { it.isNotBlank() }?.let(::File)
                ?: File(System.getProperty("user.home"), ".config/suyori/debug.keystore")
            if (custom.isFile) {
                // 固定签名的证书指纹锁定在 apps/android/signing-cert.sha256，禁止更换。
                storeFile = custom
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    sourceSets["main"].jniLibs.srcDir(layout.buildDirectory.dir("rustLibs"))
}

kotlin {
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
}

val buildCore by tasks.registering(Exec::class) {
    workingDir = rootProject.file("../..")
    commandLine("bash", "scripts/build-android.sh")
}
tasks.named("preBuild") { dependsOn(buildCore) }

dependencies {
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    implementation(platform("androidx.compose:compose-bom:2025.05.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.9.1")
}
