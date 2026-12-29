plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.frameai"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.frameai"
        minSdk = 31
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // 目标设备（真我 GT7 Pro）为 arm64；只打包 arm64 原生库，APK 体积减少约一半。
        // MediaPipe tasks-vision 0.10.20 只提供 arm64-v8a / armeabi-v7a / x86（32 位）的 JNI 库，没有 x86_64；
        // 在 x86 模拟器上做冒烟测试时加 -PwithX86=true（额外打包 32 位 x86）
        ndk {
            abiFilters += "arm64-v8a"
            if (project.hasProperty("withX86")) abiFilters += "x86"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
    androidResources { noCompress += "tflite" }
    testOptions { unitTests.isReturnDefaultValues = true }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-service:2.8.7")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    // 端侧主体检测 / 人脸 / 姿态（Google AI Edge MediaPipe Tasks）
    implementation("com.google.mediapipe:tasks-vision:0.10.20")
    // App 内独立相机（Doka 式取景 + 实时引导 + 滤镜拍照）
    val camerax = "1.4.1"
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-view:$camerax")

    testImplementation("junit:junit:4.13.2")
    debugImplementation("androidx.compose.ui:ui-tooling")
}
