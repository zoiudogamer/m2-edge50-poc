plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.metin2.poc"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.metin2.xyprobe"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "0.1-xy-probe"

        ndk {
            // ARMv9 64-bit puro do Snapdragon 7 Gen 3
            abiFilters += listOf("arm64-v8a")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}
