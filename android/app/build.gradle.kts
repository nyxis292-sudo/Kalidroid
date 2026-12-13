plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val appVersionCode = (project.findProperty("versionCode")?.toString()?.toIntOrNull()) ?: 100
val appVersionName = project.findProperty("versionName")?.toString() ?: "1.0.0"

android {
    namespace = "com.kalidroid.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.kalidroid.app"
        minSdk = 26
        targetSdk = 28
        versionCode = appVersionCode
        versionName = appVersionName

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    signingConfigs {
        create("kalidroid") {
            storeFile = file("kalidroid.p12")
            storePassword = "kalidroid"
            keyAlias = "kalidroid"
            keyPassword = "kalidroid"
            storeType = "PKCS12"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("kalidroid")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("kalidroid")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    androidResources {
        noCompress += listOf("xz", "tar", "so")
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
            keepDebugSymbols += "**/*.so"
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("com.google.android.material:material:1.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("org.tukaani:xz:1.9")
    implementation("org.apache.commons:commons-compress:1.26.2")
}
