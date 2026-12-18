import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// Release signing comes from the environment (GitHub secrets in CI); without it
// the release build falls back to the debug key so it still installs locally.
val ksPath: String? = System.getenv("KEYSTORE_PATH")
val vCode = (System.getenv("VERSION_CODE") ?: "1").toInt()
val vName = System.getenv("VERSION_NAME") ?: "0.1.0"

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.sonarpresence.recorder"
    compileSdk = 36
    ndkVersion = "28.2.13676358"   // r28: native libraries aligned for 16 KB memory pages

    defaultConfig {
        applicationId = "com.quantumbilling.sonarpresence"
        minSdk = 26
        targetSdk = 36
        versionCode = vCode
        versionName = vName
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }
        externalNativeBuild {
            cmake {
                // Oboe's prefab package needs the shared C++ runtime
                arguments += listOf("-DANDROID_STL=c++_shared", "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON")
            }
        }
    }

    signingConfigs {
        create("release") {
            if (ksPath != null) {
                storeFile = file(ksPath)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD") ?: System.getenv("KEYSTORE_PASSWORD")
                storeType = System.getenv("KEYSTORE_TYPE") ?: "pkcs12"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (ksPath != null) signingConfigs.getByName("release") else signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        prefab = true
        buildConfig = true
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

dependencies {
    implementation(project(":dsp"))
    implementation(project(":web"))
    implementation("com.google.oboe:oboe:1.9.3")   // 16 KB page size support
    implementation("androidx.core:core:1.13.1")
}
