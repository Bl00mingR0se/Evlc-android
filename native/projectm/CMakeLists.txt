# libevlc_projectm.so: libprojectM (the Milkdrop preset engine) and the small JNI bridge of E-VLC in ONE library.
#
# This is built by .github/workflows/projectm-android.yml with the Android NDK, once per CPU type, and the result is
# published as a release of the repository (see native/projectm/README.md). The build of the APK does not run this file.
#
#   cmake -S native/projectm -B build/arm64-v8a \
#         -DCMAKE_TOOLCHAIN_FILE=$ANDROID_NDK/build/cmake/android.toolchain.cmake \
#         -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-23 -DCMAKE_BUILD_TYPE=Release \
#         -DPROJECTM_SOURCE_DIR=/path/to/projectm
cmake_minimum_required(VERSION 3.21)
project(evlc_projectm LANGUAGES C CXX)

set(PROJECTM_SOURCE_DIR "" CACHE PATH "The source of libprojectM 4.x, with its submodules (the workflow fetches it)")
if(NOT EXISTS "${PROJECTM_SOURCE_DIR}/CMakeLists.txt")
    message(FATAL_ERROR "PROJECTM_SOURCE_DIR (${PROJECTM_SOURCE_DIR}) does not hold the source of libprojectM")
endif()

# libprojectM goes into the one library as a static library. Its own optional parts are not wanted: no playlist library
# (the app keeps its own list of presets), no developer UI, no tests, no install rules. The expression evaluator and the
# vector maths library come from the folders of the source (the submodules), not from the system.
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(ENABLE_PLAYLIST OFF CACHE BOOL "" FORCE)
set(ENABLE_SDL_UI OFF CACHE BOOL "" FORCE)
set(BUILD_TESTING OFF CACHE BOOL "" FORCE)
set(BUILD_DOCS OFF CACHE BOOL "" FORCE)
set(ENABLE_INSTALL OFF CACHE BOOL "" FORCE)
set(ENABLE_SYSTEM_GLM OFF CACHE BOOL "" FORCE)
set(ENABLE_SYSTEM_PROJECTM_EVAL OFF CACHE BOOL "" FORCE)
add_subdirectory("${PROJECTM_SOURCE_DIR}" projectm EXCLUDE_FROM_ALL)

add_library(evlc_projectm SHARED evlc_projectm.cpp)
set_target_properties(evlc_projectm PROPERTIES
        CXX_STANDARD 14
        CXX_STANDARD_REQUIRED ON
        CXX_VISIBILITY_PRESET hidden
        C_VISIBILITY_PRESET hidden
        VISIBILITY_INLINES_HIDDEN ON)
target_link_libraries(evlc_projectm PRIVATE libprojectM::projectM log)

# 16 KB memory pages (Android 15 on newer phones): the segments of the library are aligned to 16 KB. Nothing but the
# JNI functions is exported, so the copy of the C++ library inside it can not clash with the one of another library.
target_link_options(evlc_projectm PRIVATE
        -Wl,-z,max-page-size=16384
        -Wl,-z,common-page-size=16384
        -Wl,--exclude-libs,ALL
        -Wl,--gc-sections)
