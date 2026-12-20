import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import java.util.Properties

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.hilt) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.vanniktech.maven.publish) apply false
    // EVLC: the Python plugin (Chaquopy) is declared once, here; application/app and application/engine-app apply it (branch py-spike)
    id("com.chaquo.python") version "17.2.0" apply false
}

val vlcMajorVersionVal = 4
// The version of a build: 4.<minor>.<patch> for a stable build, 4.<minor>.<patch>-dev<n> for a debug build (the stable version
// that was current, and the count of the debug builds since it, from 1). It is made of the build number: 1, 2, 3, ... up by one
// for every stable build that is published. The patch counts from 0 to 99, then the minor goes up and the patch starts again
// at 0: build 99 is 4.0.99, build 100 is 4.1.0, build 101 is 4.1.1, build 200 is 4.2.0. The cloud build works the build number
// and n out from the builds that are published (.github/scripts/next-build-number.py) and gives them to Gradle as the
// properties evlcBuild and evlcDev (the variables ORG_GRADLE_PROJECT_evlcBuild and ORG_GRADLE_PROJECT_evlcDev). So every build
// has its own version, and the phone takes it for an update. Without the properties (a build on a computer, a sync of the IDE)
// the version is 4.0.1.
val buildNumberVal = (findProperty("evlcBuild") as? String)?.trim()?.toIntOrNull()?.takeIf { it in 1..9999 } ?: 1
val minorNumberVal = buildNumberVal / 100
val patchNumberVal = buildNumberVal % 100
val devNumberVal = (findProperty("evlcDev") as? String)?.trim()?.toIntOrNull()?.takeIf { it in 1..999 }
// The version code follows the build number, not the patch, so that it goes on going up when the minor goes up: 3800000 +
// 1000 * build number + n (n is 0 for a stable build). Android only installs an APK over another one when its code is higher,
// and this goes up with every build that is published: 4.0.2 is 3802000, 4.0.2-dev3 is 3802003, 4.0.99 is 3899000 and 4.1.0
// is 3900000. (4.0.1 was 3800071: the first build with the repaired libvlc, see .github/scripts/patch-libvlc.py, and the one
// universal ARM APK.)
val versionCodeVal = 3800000 + buildNumberVal * 1000 + (devNumberVal ?: 0)

// Remote Access release tags, shared with buildsystem/compile-remoteaccess.sh
val remoteAccessVersions = Properties().apply {
    file("buildsystem/remoteaccess.properties").inputStream().use { load(it) }
}

// E-VLC has its own application ID so that it installs next to the stable VLC (the debug build adds ".debug", see build-logic).
// Only the application ID differs from VLC: the source packages and the module namespaces stay org.videolan.*.
// The ID is also written out in files that cannot read it from here: res/xml/shortcuts.xml and res/xml/searchable.xml of
// application/vlc-android (and their copies under flavors/debug/res/xml), buildsystem/compile.sh and the fastlane files.
// The "Check the application ID" step of .github/workflows/build.yml stops the build when they do not agree with this line.
extra["appId"] = "io.github.bl00mingr0se.evlc"
extra["versionCode"] = versionCodeVal
extra["vlcMajorVersion"] = vlcMajorVersionVal
// The version name is only the version: 4.0.93 for a stable build, 4.0.93-dev2 for a test build, nothing else. The version
// code is not part of it: it is added to the file name of the APK (application/app/build.gradle.kts).
extra["versionName"] = when {
    vlcMajorVersionVal == 3 -> "3.80.0 Alpha 7"
    devNumberVal != null -> "4.$minorNumberVal.$patchNumberVal-dev$devNumberVal"
    else -> "4.$minorNumberVal.$patchNumberVal"
}
extra["remoteAccessVersion"] = remoteAccessVersions.getProperty(if (vlcMajorVersionVal == 3) "remoteAccessVersionVlc3" else "remoteAccessVersionVlc4")
extra["libvlcVersion"] = if (vlcMajorVersionVal == 3) "3.7.8" else "4.0.0-eap29"
extra["medialibraryVersion"] = if (vlcMajorVersionVal == 3) "0.13.25" else "0.13.22-vlc4"

extra["targetJVM"] = JavaVersion.VERSION_1_8
extra["targetJVMKotlin"] = "1.8"

val localProperties = Properties()
val localPropertiesFile = rootProject.file("local.properties")
if (localPropertiesFile.exists()) {
    localPropertiesFile.inputStream().use { localProperties.load(it) }
}

extra["toolchainNdkVersion"] = localProperties.getProperty("android.ndkFullVersion")
    ?: if (vlcMajorVersionVal == 3) "21.4.7075529" else "28.2.13676358"
extra["tooclchainNdkPath"] = localProperties.getProperty("android.ndkPath")
extra["targetSdkVersion"] = 36
extra["compileSdkVersion"] = 36

val versionCatalog = extensions.getByType<VersionCatalogsExtension>().named("libs")
fun ver(name: String): String = versionCatalog.findVersion(name).get().requiredVersion

extra["android_plugin_version"] = ver("agp")
extra["kotlin_version"] = ver("kotlin")
extra["kotlinx_version"] = ver("kotlinx-coroutines")
extra["kotlin_serialization_version"] = ver("kotlinx-serialization")
extra["hilt_version"] = ver("hilt")

extra["desugarLib"] = ver("desugar-jdk-libs")
extra["androidxLegacyVersion"] = ver("androidx-legacy")
extra["androidxCoreVersion"] = ver("androidx-core")
extra["appCompatVersion"] = ver("androidx-appcompat")
extra["lifecycleVersion"] = ver("lifecycle")
extra["androidxPreferencesVersion"] = ver("androidx-preference")
extra["androidxActivityVersion"] = ver("androidx-activity")
extra["androidxFragmentVersion"] = ver("androidx-fragment")
extra["androidxAnnotationVersion"] = ver("androidx-annotation")
extra["androidxRecyclerviewVersion"] = ver("androidx-recyclerview")
extra["androidxLeanbackVersion"] = ver("androidx-leanback")
extra["androidxMaterialVersion"] = ver("material")
extra["constraintLayoutVersion"] = ver("androidx-constraintlayout")
extra["windowVersion"] = ver("androidx-window")
extra["mediaVersion"] = ver("androidx-media")
extra["carVersion"] = ver("androidx-car-app")
extra["jdbcVersion"] = ver("sqlite-jdbc")
extra["viewPager2Version"] = ver("androidx-viewpager2")
extra["archVersion"] = ver("arch-core-testing")
extra["roomVersion"] = ver("room")
extra["pagingVersion"] = ver("paging")
extra["junitVersion"] = ver("junit")
extra["junitExtVersion"] = ver("junit-ext")
extra["mockito"] = ver("mockito")
extra["retrofit"] = ver("retrofit")
extra["moshi"] = ver("moshi")
extra["ktorVersion"] = ver("ktor")
extra["powerMock"] = ver("powermock")
extra["espressoVersion"] = ver("espresso")
extra["livedataTest"] = ver("livedata-testing")
extra["robolectric"] = ver("robolectric")
extra["mockk"] = ver("mockk")
extra["testRunner"] = ver("test-runner")
extra["orchestrator"] = ver("orchestrator")
extra["testCore"] = ver("test-core")

extra["publishScriptPath"] = "../../buildsystem/publish.gradle.kts"

allprojects {
    repositories {
        // The libvlc package of VLC 4 (libvlc-all 4.0.0-eap29) has a race that crashes the app with a native crash. The build
        // step "Repair libvlc" of .github/workflows/build.yml runs .github/scripts/patch-libvlc.py (read the header of that
        // file for the whole story), which writes a repaired copy of the package into this folder: the one that the workflow
        // .github/workflows/libvlc-repaired.yml published as a release of this repository (checked first), or one that the
        // script repairs itself. It is used first, so the APK holds the repaired library. Without the folder (a build that
        // did not run that step, or a repair that could not be done) the original package comes from Maven Central, as before.
        val repairedLibvlc = rootProject.file("build/repaired-libvlc")
        if (repairedLibvlc.isDirectory) {
            maven {
                name = "repairedLibvlc"
                url = uri(repairedLibvlc)
                content {
                    includeModule("org.videolan.android", "libvlc-all")
                }
            }
        }
        // The media library of the stable build: the Java classes that Gradle compiled from the folder medialibrary/ of this
        // repository, together with the native libraries of VideoLAN's published package. The build step "Build debug APK"
        // of .github/workflows/build.yml compiles the classes, and .github/scripts/fix-medialibrary.py checks that they
        // match the native part (read the header of that file) and writes the package into this folder. It is used first, so
        // the APK holds the media library of this repository. Without the folder (the debug workflow, or a build whose check
        // failed) the published package comes from Maven Central, as before. Only medialibrary-all is taken from here.
        val fixedMedialibrary = rootProject.file("build/fixed-medialibrary")
        if (fixedMedialibrary.isDirectory) {
            maven {
                name = "fixedMedialibrary"
                url = uri(fixedMedialibrary)
                content {
                    includeModule("org.videolan.android", "medialibrary-all")
                }
            }
        }
        google()
        mavenCentral()
        mavenLocal()
    }
    tasks.withType<Javadoc>().configureEach {
        val options = options as StandardJavadocDocletOptions
        options.addStringOption("Xdoclint:none", "-quiet")
        options.addStringOption("encoding", "UTF-8")
    }
    tasks.withType<KotlinCompile>().configureEach {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_1_8)
            optIn.add("kotlin.RequiresOptIn")
        }
    }
    tasks.withType<JavaCompile>().configureEach {
        sourceCompatibility = rootProject.extra["targetJVM"].toString()
        targetCompatibility = rootProject.extra["targetJVM"].toString()
        // E-VLC keeps the Java 8 target of VLC for Android on purpose; Java 21 then warns "source value 8
        // is obsolete" in every module, which only buries the real messages in the build log
        options.compilerArgs.add("-Xlint:-options")
    }
    afterEvaluate {
        val androidExt = extensions.findByName("android")
        if (androidExt != null) {
            val getCompileOptions = androidExt.javaClass.getMethod("getCompileOptions")
            val compileOptions = getCompileOptions.invoke(androidExt)
            compileOptions.javaClass.getMethod("setSourceCompatibility", JavaVersion::class.java).invoke(compileOptions, JavaVersion.VERSION_1_8)
            compileOptions.javaClass.getMethod("setTargetCompatibility", JavaVersion::class.java).invoke(compileOptions, JavaVersion.VERSION_1_8)
        }
    }
}
