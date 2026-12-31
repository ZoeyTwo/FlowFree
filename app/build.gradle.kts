plugins {
    id("com.android.application")
}

android {
    namespace = "com.flowfree"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.flowfree"
        minSdk = 28
        targetSdk = 30
        versionCode = 21
        versionName = "3.6"
        ndkVersion = "27.2.12479018"
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }

    externalNativeBuild {
        ndkBuild {
            path = file("src/main/cpp/Android.mk")
        }
    }
    defaultConfig {
        externalNativeBuild {
            ndkBuild {
                arguments += listOf("APP_STL=c++_static")
            }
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

    // AGP 9 built-in Kotlin: kotlin {} block 在 android {} 外
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation("androidx.core:core:1.18.0")
    testImplementation("junit:junit:4.13.2")
}
