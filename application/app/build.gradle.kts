import com.android.build.gradle.internal.api.ApkVariantOutputImpl

plugins {
    id("vlc.android.application")
    alias(libs.plugins.hilt)
    alias(libs.plugins.ksp)
}

val appIdVal = rootProject.extra["appId"].toString()
val versionCodeVal = rootProject.extra["versionCode"] as Int
val versionNameVal = rootProject.extra["versionName"].toString()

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
            // E-VLC is built for arm64-v8a only (every current phone): debug and release builds
            // both give one APK, named ...-arm64-v8a.apk, instead of a universal one.
            isEnable = true
            reset()
            include("arm64-v8a")
            isUniversalApk = false
        }
    }

    lint {
        abortOnError = false
        disable += listOf("MissingTranslation", "ExtraTranslation")
    }

    val abiCodes = mapOf("armeabi-v7a" to 5, "arm64-v8a" to 6, "x86" to 7, "x86_64" to 8)

    applicationVariants.all {
        val variant = this
        outputs.all {
            val outputImpl = this as? ApkVariantOutputImpl
            val abiName = outputImpl?.filters?.find { it.filterType == com.android.build.OutputFile.ABI }?.identifier ?: "all"
            var abiCode = abiCodes[abiName] ?: 0
            if (variant.buildType.name == "vlcBundle") {
                abiCode = 9
            }

            outputImpl?.versionCodeOverride = 10000000 + (variant.versionCode) + abiCode
            // The file name of the APK, e.g. EVLC-Media-Player-4.0.0-preview-3800070-debug-arm64-v8a.apk. The version name is
            // "4.0.0-preview - 3800070": swapping only the spaces for dashes made "---" in the name, so every run of
            // spaces and dashes becomes one "-" instead.
            val versionPart = variant.versionName.replace(Regex("[\\s-]+"), "-").trim('-')
            var outputName = "EVLC-Media-Player-$versionPart"
            if (variant.buildType.name == "debug") outputName += "-debug"
            outputName += "-$abiName.apk"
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
