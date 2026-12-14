plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "li.joye.yakuyomi.inference"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig.minSdk = 26
    defaultConfig.consumerProguardFiles("consumer-rules.pro")

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin.compilerOptions.optIn.add("li.joye.yakuyomi.engine.InternalEngineApi")

dependencies {
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.okhttp.core)
}
