plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.sensorvault.collector"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.sensorvault.collector"
        minSdk = 31
        targetSdk = 31
        versionCode = 13
        versionName = "1.6.6"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.google.android.material:material:1.11.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.7.0")
    implementation("androidx.work:work-runtime-ktx:2.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")

    // Streaming .tar.zst export (native Zstd JNI + built-in zero-dependency POSIX/PAX TAR writer)
    implementation("com.github.luben:zstd-jni:1.5.5-11@aar")

    // Privileged non-root authorization frameworks (Shizuku / Sui & Dhizuku)
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    implementation("io.github.iamr0s:Dhizuku-API:2.5.4")

    // Xposed API stubs: compile-only, provided at runtime by LSPosed.
    compileOnly(files("libs/xposed-api-stubs.jar"))
}
