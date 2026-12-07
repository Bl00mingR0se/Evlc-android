// =====================================================================================================================
// evlc_projectm.cpp: the bridge between E-VLC (Kotlin) and libprojectM, the library that draws Milkdrop presets
// =====================================================================================================================
//
// WHY THIS FILE IS HERE
//
//   E-VLC's visualizer can show Milkdrop style presets (".milk" files) that the user imports from the phone. The engine
//   that reads and draws such a preset is libprojectM (https://github.com/projectM-visualizer/projectm, GNU Lesser
//   General Public License 2.1 or later). It is a C library with a small C interface and it officially supports Android
//   (OpenGL ES 3). This file gives that interface to Kotlin through JNI, in the smallest form that does the job: make an
//   engine on the OpenGL thread, give it the sound, load a preset, draw a frame, destroy it.
//
//   It is not built by the build of the APK. The manual workflow .github/workflows/projectm-android.yml compiles it
//   together with libprojectM (as one library per CPU type, libevlc_projectm.so) and publishes the result as a release of
//   this repository; the build of the APK takes the library from there. See native/projectm/README.md.
//
// HOW IT IS USED (the Kotlin side is gui/visualizer/projectm/ProjectMNative.kt)
//
//   Every function is called on the OpenGL thread of the visualizer screen (GLSurfaceView), with its context current.
//   The "handle" that nativeCreate returns is a pointer to an Engine, and 0 means "it could not be made".
//
// WHAT IT PROTECTS
//
//   A preset is a program (it has expressions that projectM evaluates every frame), written by someone else. This file
//   makes sure that an error of any kind that can be caught here (a C++ exception, a preset that projectM refuses) is
//   given back to Kotlin as a message and never ends the app. A crash that cannot be caught (a bug in the engine, an
//   expression that runs wild) is handled on the Kotlin side: the preset is written down before it is loaded, and a preset
//   that was being loaded when the app died is not shown again.
//
// =====================================================================================================================

#include <jni.h>
#include <android/log.h>

#include <algorithm>
#include <cstdint>
#include <cstring>
#include <exception>
#include <string>

#include <projectM-4/projectM.h>

#define TAG "VLC/ProjectM"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)

namespace {

/** What one visualizer screen owns: the projectM engine and the reason why the last preset was refused */
struct Engine {
    projectm_handle pm = nullptr;
    std::string failure;
};

/** Called by projectM, inside projectm_load_preset_file, when a preset can not be loaded */
void onPresetFailed(const char* /*filename*/, const char* message, void* userData) {
    auto* engine = static_cast<Engine*>(userData);
    if (engine == nullptr) return;
    engine->failure = (message != nullptr && message[0] != '\0') ? message : "the preset could not be loaded";
}

/**
 * JNI wants "modified UTF-8" and aborts (in a debuggable app) on anything else, and a message of a library can hold any
 * bytes: only printable ASCII is kept.
 */
std::string printable(const std::string& text) {
    std::string out;
    out.reserve(std::min<size_t>(text.size(), 300));
    for (char c : text) {
        if (out.size() >= 300) break;
        const auto byte = static_cast<unsigned char>(c);
        out.push_back((byte >= 0x20 && byte < 0x7f) ? c : '?');
    }
    return out;
}

jstring toJava(JNIEnv* env, const std::string& text) {
    return env->NewStringUTF(printable(text).c_str());
}

Engine* engineOf(jlong handle) {
    return reinterpret_cast<Engine*>(handle);
}

/** The text of a Java string as UTF-8 bytes, empty when there is none */
std::string textOf(JNIEnv* env, jstring value) {
    if (value == nullptr) return std::string();
    const char* chars = env->GetStringUTFChars(value, nullptr);
    if (chars == nullptr) return std::string();
    std::string text(chars);
    env->ReleaseStringUTFChars(value, chars);
    return text;
}

}  // namespace

extern "C" {

/**
 * Makes the engine. The OpenGL ES 3 context of the calling thread has to be current, or projectM can not make its
 * textures and shaders: then 0 is returned.
 *
 * @param texturePath the folder that the presets' pictures are looked for in, may be empty
 * @param meshWidth,meshHeight the size of the grid of the warp mesh (a smaller grid is lighter for a phone)
 * @param fps the frame rate that projectM paces its animation with
 */
JNIEXPORT jlong JNICALL
Java_org_videolan_vlc_gui_visualizer_projectm_ProjectMNative_nativeCreate(JNIEnv* env, jobject /*thiz*/, jint width, jint height,
                                                                          jstring texturePath, jint meshWidth, jint meshHeight, jint fps) {
    try {
        auto* engine = new Engine();
        engine->pm = projectm_create();
        if (engine->pm == nullptr) {
            LOGW("projectm_create failed (is an OpenGL ES 3 context current?)");
            delete engine;
            return 0;
        }
        projectm_set_window_size(engine->pm, static_cast<size_t>(std::max(width, 1)), static_cast<size_t>(std::max(height, 1)));
        projectm_set_mesh_size(engine->pm, static_cast<size_t>(std::max(meshWidth, 8)), static_cast<size_t>(std::max(meshHeight, 6)));
        projectm_set_fps(engine->pm, std::max(fps, 10));
        // The app decides which preset is shown and when it changes, not the engine
        projectm_set_preset_locked(engine->pm, true);
        projectm_set_soft_cut_duration(engine->pm, 2.0);
        projectm_set_aspect_correction(engine->pm, true);
        projectm_set_preset_switch_failed_event_callback(engine->pm, onPresetFailed, engine);
        const std::string textures = textOf(env, texturePath);
        if (!textures.empty()) {
            const char* paths[1] = {textures.c_str()};
            projectm_set_texture_search_paths(engine->pm, paths, 1);
        }
        LOGI("projectM engine made (%d x %d)", width, height);
        return reinterpret_cast<jlong>(engine);
    } catch (const std::exception& e) {
        LOGW("nativeCreate: %s", e.what());
    } catch (...) {
        LOGW("nativeCreate: unknown error");
    }
    return 0;
}

/** The surface changed its size */
JNIEXPORT void JNICALL
Java_org_videolan_vlc_gui_visualizer_projectm_ProjectMNative_nativeResize(JNIEnv* /*env*/, jobject /*thiz*/, jlong handle, jint width, jint height) {
    Engine* engine = engineOf(handle);
    if (engine == nullptr || engine->pm == nullptr) return;
    try {
        projectm_set_window_size(engine->pm, static_cast<size_t>(std::max(width, 1)), static_cast<size_t>(std::max(height, 1)));
    } catch (...) {
        LOGW("nativeResize: error");
    }
}

/**
 * Gives the engine the latest bit of the sound: unsigned 8 bit samples around 128, one channel.
 * @param samples the bytes of one capture
 * @param count how many of them to use
 */
JNIEXPORT void JNICALL
Java_org_videolan_vlc_gui_visualizer_projectm_ProjectMNative_nativeAddPcm(JNIEnv* env, jobject /*thiz*/, jlong handle, jbyteArray samples, jint count) {
    Engine* engine = engineOf(handle);
    if (engine == nullptr || engine->pm == nullptr || samples == nullptr || count <= 0) return;
    uint8_t buffer[2048];
    const jsize available = env->GetArrayLength(samples);
    const jsize use = std::min<jsize>(std::min<jsize>(count, available), static_cast<jsize>(sizeof(buffer)));
    if (use <= 0) return;
    env->GetByteArrayRegion(samples, 0, use, reinterpret_cast<jbyte*>(buffer));
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return;
    }
    try {
        projectm_pcm_add_uint8(engine->pm, buffer, static_cast<unsigned int>(use), PROJECTM_MONO);
    } catch (...) {
        LOGW("nativeAddPcm: error");
    }
}

/**
 * Loads a preset file.
 * @return null when it is loaded, else why it was not (the engine goes on showing the preset it had)
 */
JNIEXPORT jstring JNICALL
Java_org_videolan_vlc_gui_visualizer_projectm_ProjectMNative_nativeLoadPreset(JNIEnv* env, jobject /*thiz*/, jlong handle, jstring path, jboolean smooth) {
    Engine* engine = engineOf(handle);
    if (engine == nullptr || engine->pm == nullptr) return toJava(env, "there is no engine");
    const std::string file = textOf(env, path);
    if (file.empty()) return toJava(env, "no preset file");
    engine->failure.clear();
    try {
        projectm_load_preset_file(engine->pm, file.c_str(), smooth == JNI_TRUE);
    } catch (const std::exception& e) {
        return toJava(env, std::string("error: ") + e.what());
    } catch (...) {
        return toJava(env, "unknown error");
    }
    if (!engine->failure.empty()) return toJava(env, engine->failure);
    return nullptr;
}

/** Draws one frame into the framebuffer that is bound (the surface of the GLSurfaceView) */
JNIEXPORT void JNICALL
Java_org_videolan_vlc_gui_visualizer_projectm_ProjectMNative_nativeRender(JNIEnv* /*env*/, jobject /*thiz*/, jlong handle) {
    Engine* engine = engineOf(handle);
    if (engine == nullptr || engine->pm == nullptr) return;
    try {
        projectm_opengl_render_frame(engine->pm);
    } catch (...) {
        LOGW("nativeRender: error");
    }
}

/** Destroys the engine. The OpenGL context that made it has to be current, so that its objects can be deleted. */
JNIEXPORT void JNICALL
Java_org_videolan_vlc_gui_visualizer_projectm_ProjectMNative_nativeDestroy(JNIEnv* /*env*/, jobject /*thiz*/, jlong handle) {
    Engine* engine = engineOf(handle);
    if (engine == nullptr) return;
    try {
        if (engine->pm != nullptr) projectm_destroy(engine->pm);
    } catch (...) {
        LOGW("nativeDestroy: error");
    }
    delete engine;
}

/** The version of libprojectM that this library holds, for the log and the About text */
JNIEXPORT jstring JNICALL
Java_org_videolan_vlc_gui_visualizer_projectm_ProjectMNative_nativeVersion(JNIEnv* env, jobject /*thiz*/) {
    char* version = projectm_get_version_string();
    std::string text = version != nullptr ? version : "unknown";
    if (version != nullptr) projectm_free_string(version);
    return toJava(env, text);
}

}  // extern "C"
