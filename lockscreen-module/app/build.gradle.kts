plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.ankit.faceid.lockscreen"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.ankit.faceid.lockscreen"
        // The hook targets Android 17 (API 37) SystemUI; the nearest locally
        // available SDK is 35. Everything used here exists since API 33.
        minSdk = 33
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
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

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
}

dependencies {
    // Provided by LSPosed at runtime, never packaged into the module APK.
    compileOnly("io.github.libxposed:api:102.0.0")
    // Annotation types referenced by the libxposed API signatures.
    compileOnly("androidx.annotation:annotation-jvm:1.8.1")
}
