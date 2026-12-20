import com.android.build.gradle.internal.api.ApkVariantOutputImpl

plugins {
    id("vlc.android.application")
    // EVLC: the version of the Python plugin (Chaquopy) is declared in the root build file
    id("com.chaquo.python")
}

// EVLC: add-on engine (branch py-spike). A second, small app: the Python part of the add-on engine runs in it, under its own user id,
// with no permission at all (no network, no storage). EVLC (the main app) talks to it over a service that only an app signed with
// the same key may bind. Chaquopy (MIT) is only in this app, so the main app stays smaller.
val versionCodeVal = rootProject.extra["versionCode"] as Int
val versionNameVal = rootProject.extra["versionName"].toString()
// EVLC: add-on engine: the application ID of the engine is the one of the main app (build.gradle.kts, extra["appId"]) plus ".engine"
// (the debug build adds ".debug" through the convention plugin). The check in .github/scripts/check-app-id.py forbids a spelled-out ID.
val engineIdVal = rootProject.extra["appId"].toString() + ".engine"

// EVLC: the same CPU rule as application/app: -PevlcAbi=arm64-v8a or -PevlcAbi=armeabi-v7a keeps the native libraries of that CPU type only
val knownAbis = listOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64")
val requestedAbi: String? = (providers.gradleProperty("evlcAbi").orNull ?: providers.gradleProperty("android.injected.build.abi").orNull)
    ?.split(',')
    ?.map { it.trim() }
    ?.firstOrNull { it in knownAbis }
val packagedAbis: List<String> = requestedAbi?.let { listOf(it) } ?: listOf("arm64-v8a", "armeabi-v7a")

chaquopy {
    defaultConfig {
        // EVLC: arm64 Python 3.13; 32-bit ARM has no Python newer than 3.11 (the same rule as application/app)
        version = if (requestedAbi == "arm64-v8a") "3.13" else "3.11"
    }
}

android {
    namespace = "io.github.bl00mingr0se.evlc.engine"

    compileOptions {
        // EVLC: the engine uses no java.time or streams, so it needs no desugaring library
        isCoreLibraryDesugaringEnabled = false
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }

    defaultConfig {
        applicationId = engineIdVal
        versionCode = versionCodeVal
        versionName = versionNameVal
        ndk {
            abiFilters.addAll(packagedAbis)
        }
    }

    signingConfigs {
        // EVLC: the same fixed debug key as application/app. The main app and the engine only talk to each other (signature
        // permission) when the same key signed both. This is not a release key.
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

    buildTypes {
        getByName("signedRelease") {
            signingConfig = signingConfigs.getByName("release")
        }
    }

    // EVLC: the version code and the file name follow the rule of the main app (the CPU part: arm32 = 5, arm64 = 6), and the
    // CPU type comes BEFORE the kind in the name (EVLC-Add-on-Engine-4.1.20-dev3-3920003-arm64-v8a-debug.apk): the updater of the
    // main app picks files by "-debug-<cpu>.apk" or "-release-<cpu>.apk", and must never take an engine file for an update of itself.
    val abiCodes = mapOf("armeabi-v7a" to 5, "arm64-v8a" to 6, "x86" to 7, "x86_64" to 8)
    val cpuCode = if (requestedAbi == null) 6 else (abiCodes[requestedAbi] ?: 0)
    val cpuLabel = requestedAbi ?: "universal-arm"

    applicationVariants.all {
        val variant = this
        outputs.all {
            val outputImpl = this as? ApkVariantOutputImpl
            outputImpl?.versionCodeOverride = 10000000 + variant.versionCode + cpuCode
            val versionPart = variant.versionName.replace(Regex("[\\s-]+"), "-").trim('-')
            val kind = if (variant.buildType.name == "debug") "debug" else "release"
            outputImpl?.outputFileName = "EVLC-Add-on-Engine-$versionPart-$versionCodeVal-$cpuLabel-$kind.apk"
        }
    }
}
