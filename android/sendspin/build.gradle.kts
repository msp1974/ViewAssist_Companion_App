plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.msp1974.sendspin"
    compileSdk {
        version = release(37) {minorApiLevel = 2}
    }

    defaultConfig {
        minSdk = 26

        consumerProguardFiles("consumer-rules.pro")
        ndk {
            // Same ABIs as :app (no 32-bit x86: webrtc-apm has no library for it).
            abiFilters.add("arm64-v8a")
            abiFilters.add("armeabi-v7a")
            abiFilters.add("x86_64")
        }
        externalNativeBuild {
            cmake {
                arguments += listOf(
                    "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON",
                    "-DANDROID_STL=c++_static"
                )
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
    externalNativeBuild {
        cmake {
            path("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlin {
        compilerOptions {
            jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11
        }
    }
}
