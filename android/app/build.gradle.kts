import java.io.FileInputStream
import java.util.Properties
import kotlin.toString

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.hilt)
    alias(libs.plugins.ksp)
    id("com.google.gms.google-services")
    id("com.google.firebase.crashlytics")
}

tasks.register("printVersionName") {
    group = "custom"
    description = "Output version name for use in env vars"
    doLast {
        println(android.defaultConfig.versionName)
    }
}

android {
    namespace = "com.msp1974.vacompanion"
    compileSdk {
        version = release(37) {minorApiLevel = 2}
    }

    // versionCode: version.properties holds the baseline, committed and changed only when a release
    // is cut, so builds never modify a tracked file. The running counter for local builds is in
    // .version-counter (git-ignored), so discarding changes, rebasing or switching branches can't
    // lower it, which would make a device refuse the installation as a downgrade. The code is the larger
    // of the two plus one. It only moves up for a build that makes an APK or bundle; syncing,
    // lint and unit tests reuse the current number.
    val versionPropsFile = file("../version.properties")
    val versionCounterFile = file("../.version-counter")
    val code: Int
    if (versionPropsFile.canRead()) {
        val versionProps = Properties()
        FileInputStream(versionPropsFile).use { versionProps.load(it) }
        val baseline = versionProps["VERSION_CODE"].toString().trim().toInt()
        val counter = versionCounterFile.takeIf { it.canRead() }?.readText()?.trim()?.toIntOrNull() ?: 0
        val current = maxOf(baseline, counter)
        //noinspection WrongGradleMethod
        val makesPackage = gradle.startParameter.taskNames.any { task ->
            listOf("assemble", "install", "bundle", "package").any { task.contains(it, ignoreCase = true) }
        }
        code = if (makesPackage) current + 1 else current
        if (makesPackage) versionCounterFile.writeText(code.toString())
    } else {
        throw GradleException("Could not read version.properties!")
    }

    defaultConfig {
        applicationId = "com.msp1974.vacompanion"
        minSdk = 26
        //noinspection OldTargetApi
        targetSdk = 36
        versionName = "0.15.0-beta2"
        versionCode = code
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("long", "BUILD_TIME", "${System.currentTimeMillis()}L")
    }

    buildFeatures {
        buildConfig = true
    }

    signingConfigs {
        create("release") {
            storeFile = file(System.getenv("KEYSTORE_FILE") ?: "release.keystore")
            storePassword = System.getenv("KEYSTORE_PASSWORD")
            keyAlias = System.getenv("KEY_ALIAS")
            keyPassword = System.getenv("KEY_PASSWORD")
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("release")
            ndk {
                debugSymbolLevel = "FULL"
            }
        }
    }

    // Two flavors so the "all ARM" APK doesn't also carry x86 libraries:
    //   arm -> universal APK (arm64-v8a + armeabi-v7a) plus one APK per ARM ABI
    //   x86 -> x86_64 only (webrtc-apm ships no 32-bit x86 library)
    flavorDimensions += "abi"
    productFlavors {
        create("arm") {
            dimension = "abi"
            ndk {
                //noinspection ChromeOsAbiSupport
                abiFilters += listOf("arm64-v8a", "armeabi-v7a")
            }
        }
        create("x86") {
            dimension = "abi"
            ndk {
                abiFilters += listOf("x86_64")
            }
        }
    }

    // Per-ABI APKs. For the arm flavor the "universal" APK is the combined ARM one,
    // because it contains only the ABIs left by the flavor's abiFilters.
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64")
            isUniversalApk = true
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

androidComponents {
    onVariants { variant ->
        variant.outputs.forEach { output ->
            val impl = output as? com.android.build.api.variant.impl.VariantOutputImpl ?: return@forEach
            val abi = impl.filters
                .firstOrNull { it.filterType == com.android.build.api.variant.FilterConfiguration.FilterType.ABI }
                ?.identifier ?: "universal"
            // e.g. vaca-0.14.2-arm-release-universal.apk, vaca-0.14.2-arm-release-arm64-v8a.apk
            val name = "vaca-${impl.versionName.get()}-${variant.flavorName}-${variant.buildType}-$abi.apk"
            impl.outputFileName.set(name)
        }
    }
}


dependencies {

    implementation(project(":microfeatures"))
    implementation(project(":webrtc-apm"))
    implementation(project(":sendspin"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.core.splashscreen)
    implementation(platform(libs.firebase.bom))
    implementation(libs.firebase.analytics)
    implementation(libs.firebase.crashlytics.ndk)
    implementation(libs.play.services.base)
    implementation (libs.androidx.material.icons.extended)
    implementation (libs.androidx.preference.ktx)
    implementation (libs.timber)
    implementation (libs.onnxruntime.android)
    implementation (libs.semver)
    implementation (libs.androidx.webkit)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.compose)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.view)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.litert) {
        // ai-delivery is LiteRT's optional Play Feature Delivery path for downloading models
        // over-the-air - unused here since wake-word models ship in assets/. It drags in
        // asset-delivery -> work-runtime -> Room 2.5.0, whose generated WorkDatabase R8 can't
        // reconstruct, crashing every release build at process start before any app code runs.
        exclude(group = "com.google.android.play", module = "ai-delivery")
    }
    implementation(libs.androidx.lifecycle.service)
    implementation(libs.ktor.network)
    implementation(libs.ktor.client.core) // Ktor-Core
    implementation(libs.ktor.client.okhttp) // Ktor-Engine
    implementation(libs.ktor.serialization.kotlinx.json) // Ktor- To work with Serialization
    implementation(libs.ktor.client.content.negotiation) // Serialization
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.ui.test.junit4)
    debugImplementation(libs.androidx.ui.tooling)
    debugImplementation(libs.androidx.ui.test.manifest)
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.exoplayer.hls)
    implementation(libs.mlkit.face.detection)
    implementation(libs.hilt.android)
    ksp(libs.hilt.android.compiler)
    ksp(libs.kotlin.metadata.jvm)
    annotationProcessor(libs.kotlin.metadata.jvm)
}
