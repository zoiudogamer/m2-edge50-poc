plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.metin2.poc"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.metin2.poc"
        minSdk = 28 // Android 9.0+ (compatível com Pocophone F1 Android 9/10 e Android 11..15)
        targetSdk = 34
        versionCode = 1
        versionName = "0.1-pocof1"

        ndk {
            // 64-bit arm64-v8a (Snapdragon 845 do Pocophone F1 e superiores)
            abiFilters += listOf("arm64-v8a")
        }
    }

    androidResources {
        noCompress += "tflite"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("org.tensorflow:tensorflow-lite:2.16.1")
    implementation("org.tensorflow:tensorflow-lite-api:2.16.1")
    implementation("org.tensorflow:tensorflow-lite-gpu:2.16.1")
    implementation("org.tensorflow:tensorflow-lite-gpu-api:2.16.1")
}
