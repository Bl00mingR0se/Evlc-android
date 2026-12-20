import com.android.build.gradle.internal.api.ApkVariantOutputImpl

plugins {
    id("vlc.android.application")
    alias(libs.plugins.hilt)
    alias(libs.plugins.ksp)
    // EVLC: Python engine test (branch py-spike); the version of the plugin is declared in the root build file
    id("com.chaquo.python")
}

val appIdVal = rootProject.extra["appId"].toString()
val versionCodeVal = rootProject.extra["versionCode"] as Int
val versionNameVal = rootProject.extra["versionName"].toString()

// The CPU types whose native libraries go into the APK. E-VLC is built as one universal ARM APK: arm64-v8a (every current
// phone) and armeabi-v7a (older 32-bit phones) in the same file, no x86 or x86_64 (those only matter for an emulator).
//
// For a one-off build for an emulator that is not ARM, pass the property that Android Studio sets for the device it runs
// on: ./gradlew assembleDebug -Pandroid.injected.build.abi=x86_64. That ABI (the first known one of the list, as the
// Android Gradle Plugin does) is packaged instead of the ARM pair, for that build only; the default below, the one CI
// publishes, is not changed and no file has to be edited for it.
// EVLC: split APKs. Without a requested CPU type the build is the universal ARM APK (both types in one file). The workflows
// build each release and debug APK twice instead, with -PevlcAbi=arm64-v8a and then -PevlcAbi=armeabi-v7a: two
// smaller files, named ...-release-arm64-v8a.apk and ...-release-armeabi-v7a.apk (the updater of the app picks the one that
// fits the phone). The version codes keep their order (arm32 = 5, arm64 = 6 on top of the build number).
val universalArmAbis = listOf("arm64-v8a", "armeabi-v7a")
val knownAbis = listOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64")
// EVLC: split APKs. "evlcAbi" is the property of the build workflows (-PevlcAbi=arm64-v8a). The Android Gradle Plugin's own
// "android.injected.build.abi" is still read (an emulator one-off build), but it makes the plugin build for deployment from an
// IDE: it then puts no APK into build/outputs/apk, which is where the workflows look.
val requestedAbi: String? = (providers.gradleProperty("evlcAbi").orNull ?: providers.gradleProperty("android.injected.build.abi").orNull)
    ?.split(',')
    ?.map { it.trim() }
    ?.firstOrNull { it in knownAbis }
val packagedAbis: List<String> = requestedAbi?.let { listOf(it) } ?: universalArmAbis

// EVLC: Python engine test (branch py-spike): CPython for Android by Chaquopy (MIT), no pip packages
chaquopy {
    defaultConfig {
        version = if (requestedAbi == "arm64-v8a") "3.13" else "3.11" // EVLC: arm64 3.13, arm32 (and the universal file) 3.11: 32-bit ARM has no Python newer than 3.11
    }
}

android {
    namespace = "org.videolan.mobile.app"

    packaging {
        jniLibs {
            // The native libraries stay uncompressed in the APK, each one starting on a 16 KB boundary (the Android Gradle
            // Plugin lays them out that way): the packaging that devices with 16 KB memory pages need. A native library that
            // E-VLC builds itself also has to be linked with -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384
            // (the CI build reports the alignment of every library of the APK, see the "16 KB page alignment" step).
            useLegacyPackaging = false
            pickFirsts += listOf(
                "lib/armeabi-v7a/libc++_shared.so",
                "lib/armeabi/libc++_shared.so",
                "lib/arm64-v8a/libc++_shared.so",
                "lib/x86/libc++_shared.so",
                "lib/x86_64/libc++_shared.so"
            )
        }
        resources {
            excludes += listOf("META-INF/INDEX*", "META-INF/io.netty*", "META-INF/versions/9/OSGI-INF/MANIFEST.MF")
        }
    }

    dataBinding {
        enable = true
    }

    flavorDimensions += "abi"

    defaultConfig {
        applicationId = appIdVal
        versionCode = versionCodeVal
        versionName = versionNameVal
        vectorDrawables.useSupportLibrary = true
        multiDexEnabled = true

        // Only the native libraries of these CPU types are packaged, whatever the AARs of libvlc and the medialibrary hold
        // (they come with all four). Together with "splits.abi" disabled below this gives one single .apk file.
        ndk {
            abiFilters.addAll(packagedAbis)
        }

        testInstrumentationRunner = "org.videolan.vlc.MultidexTestRunner"
        testInstrumentationRunnerArguments["clearPackageData"] = "true"
    }

    signingConfigs {
        // Debug builds are signed with one fixed, debug-only key that is kept in the repository, so a
        // new debug build installs over the previous one instead of failing with a signature conflict.
        // (Without it the Android Gradle Plugin makes a new random debug key on every CI runner.)
        // This is not a release key: never use it for anything that gets published.
        getByName("debug") {
            val fixedDebugKey = rootProject.file(".github/signing/debug.keystore")
            if (fixedDebugKey.exists()) {
                storeFile = fixedDebugKey
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
        create("release") {
            if (providers.gradleProperty("keyStoreFile").isPresent) {
                storeFile = file(providers.gradleProperty("keyStoreFile").get())
                keyAlias = providers.gradleProperty("storealias").orNull
                val envPwd = System.getenv("PASSWORD_KEYSTORE")
                if (!envPwd.isNullOrEmpty()) {
                    storePassword = envPwd
                    keyPassword = envPwd
                } else {
                    storePassword = providers.gradleProperty("storepwd").orNull
                    keyPassword = providers.gradleProperty("storepwd").orNull
                }
            }
        }
    }

    androidComponents {
        beforeVariants(selector().withBuildType("vlcBundle")) { variantBuilder ->
            variantBuilder.minSdk = 30
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        getByName("signedRelease") {
            signingConfig = signingConfigs.getByName("release")
        }
        getByName("vlcBundle")
        getByName("vlcBundleAmazon")
        getByName("debug")
        getByName("dev")
    }

    sourceSets {
        getByName("release") {
            manifest.srcFile("flavors/release/AndroidManifest.xml")
        }
        getByName("signedRelease") {
            manifest.srcFile("flavors/release/AndroidManifest.xml")
        }
    }

    bundle {
        language {
            enableSplit = false
        }
    }

    splits {
        abi {
            // No ABI splits: Gradle gives one universal APK, not one per CPU type. Which CPU types it holds is decided by
            // "ndk.abiFilters" in defaultConfig (the two settings cannot be used together).
            isEnable = false
        }
    }

    lint {
        abortOnError = false
        disable += listOf("MissingTranslation", "ExtraTranslation")
    }

    // The CPU part of the version code. The universal ARM APK keeps the code (6) of the arm64-v8a-only APK that came before
    // it: Android refuses to install an update that has a lower version code, so a lower one would force an uninstall.
    val abiCodes = mapOf("armeabi-v7a" to 5, "arm64-v8a" to 6, "x86" to 7, "x86_64" to 8)
    val cpuCode = if (requestedAbi == null) 6 else (abiCodes[requestedAbi] ?: 0)
    // The CPU part of the file name: "universal-arm" for the default build, the CPU type itself for a one-off build.
    val cpuLabel = requestedAbi ?: "universal-arm"

    applicationVariants.all {
        val variant = this
        outputs.all {
            val outputImpl = this as? ApkVariantOutputImpl
            var abiCode = cpuCode
            if (variant.buildType.name == "vlcBundle") {
                abiCode = 9
            }

            outputImpl?.versionCodeOverride = 10000000 + (variant.versionCode) + abiCode
            // The file name of the APK: the version name, the version code, the type and the CPU part, e.g.
            // EVLC-Media-Player-4.0.93-3893000-universal-arm.apk for a stable build (the workflow puts "release" before the CPU
            // part) and EVLC-Media-Player-4.0.93-dev2-3893002-debug-universal-arm.apk for a test build. The version name holds
            // only the version ("4.0.93", "4.0.93-dev2"); the code is added here because the build number script and the
            // download page read it from the file name. Every run of spaces and dashes in the version name becomes one "-".
            val versionPart = variant.versionName.replace(Regex("[\\s-]+"), "-").trim('-')
            var outputName = "EVLC-Media-Player-$versionPart-$versionCodeVal"
            if (variant.buildType.name == "debug") outputName += "-debug"
            outputName += "-$cpuLabel.apk"
            outputImpl?.outputFileName = outputName
        }
    }
}

dependencies {
    implementation(project(":application:vlc-android"))
    implementation(project(":application:television"))
    implementation(project(":application:remote-access-server"))
    testImplementation(project(":application:television"))
    testImplementation(project(":application:remote-access-server"))

    androidTestImplementation(libs.androidx.test.espresso.contrib)
    androidTestImplementation(libs.androidx.test.espresso.core)
    androidTestImplementation(libs.androidx.test.espresso.intents)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.room.testing)
    testImplementation(libs.androidx.arch.core.testing)
    androidTestImplementation(libs.androidx.arch.core.testing)
    androidTestImplementation(libs.androidx.test.ext.junit)
    coreLibraryDesugaring(libs.desugar.jdk.libs)
    androidTestUtil(libs.androidx.test.orchestrator)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.mockito.core)
    testImplementation(libs.mockk)
    testImplementation(libs.powermock.api.mockito2)
    testImplementation(libs.powermock.module.junit4)
    testImplementation(libs.livedata.testing.ktx)
    testImplementation(libs.robolectric)
    androidTestImplementation("com.android.support:multidex:1.0.3")
    androidTestImplementation(libs.uiautomator)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.falcon)
    androidTestImplementation(libs.screengrab)

    // Hilt
    implementation(libs.hilt.android)
    ksp(libs.hilt.android.compiler)
}
