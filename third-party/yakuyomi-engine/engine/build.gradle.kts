plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "li.joye.yakuyomi.engine"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig.minSdk = 26

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin.compilerOptions.optIn.add("li.joye.yakuyomi.engine.InternalEngineApi")

dependencies {
    api(project(":manyu-inference-core"))
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.okhttp.core)
    // 韩文 OCR：PaddleOCR PP-OCRv5 Korean rec（ONNX）。日文仍走 NCNN CTC。
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.20.0")
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.withType<Test>().configureEach { useJUnitPlatform() }
