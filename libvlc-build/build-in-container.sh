#!/bin/bash
# Builds libvlc.so, libvlcjni.so and libc++_shared.so of one CPU type. It runs INSIDE VideoLAN's Android build image
# (registry.videolan.org/vlc-debian-android), the one that libvlcjni's own CI builds in, with the work folder mounted as /work:
#
#   /work/libvlcjni        libvlcjni with VLC in vlc/ (prepare-sources.sh made it)
#   /work/out/<abi>        what this script writes
#
#   build-in-container.sh <arm64-v8a | armeabi-v7a | x86_64 | x86>
#
# What it does is what libvlcjni's CI does (buildsystem/gitlab/.gitlab-ci.yml, job build-libvlc-*): compile-libvlc.sh with
# VideoLAN's finished contribs ("prebuilt contribs", the libraries VLC needs, built by VideoLAN for the same VLC commit).
# It does NOT pass --release, because the published package is not a release build either: it was built with assertions
# (its libvlc.so holds the message of 210 of them), and a library that is meant to take the place of it keeps that.
# Then libvlc.so and libvlcjni.so are stripped (llvm-strip --strip-unneeded; ndk-build has already stripped them, which this only
# confirms), as the published ones are.
#
# The image is used as it is meant to be: as its own user (videolan, uid 499), which has to own /work. The workflow gives the
# folder to that user before the run and takes it back after.
set -euo pipefail

abi="${1:?the CPU type}"
case "$abi" in
  arm64-v8a)   arch=arm64;  triplet=aarch64-linux-android; job=android-arm64 ;;
  armeabi-v7a) arch=arm;    triplet=arm-linux-androideabi; job=android-arm ;;
  x86_64)      arch=x86_64; triplet=x86_64-linux-android;  job=android-x86_64 ;;
  x86)         arch=x86;    triplet=i686-linux-android;    job=android-x86 ;;
  *) echo "unknown CPU type '$abi'" >&2; exit 2 ;;
esac

cd /work/libvlcjni
out="/work/out/$abi"
rm -rf "$out"
mkdir -p "$out"

echo "### the image"
echo "NDK:   $(grep '^Pkg.Revision' "$ANDROID_NDK/source.properties")"
echo "clang: $(clang --version | head -n 1)"
echo "cores: $(nproc)"
df -h /work | tail -n 1

# The same two steps as libvlcjni's CI: the last VLC commit that changed the contribs, and the address of the finished
# contribs of that commit (VLC's own scripts do both)
contrib_sha="$(cd vlc && extras/ci/get-contrib-sha.sh "$job")"
url="https://artifacts.videolan.org/vlc/${job}/vlc-contrib-${triplet}-${contrib_sha}.tar.bz2"
echo "### finished contribs of VideoLAN: $url"
if ! vlc/extras/ci/check-url.sh "$url"; then
  echo "VideoLAN does not publish the contribs of commit $contrib_sha for $abi (any more); building them takes much longer and is not set up" >&2
  exit 4
fi
export VLC_PREBUILT_CONTRIBS_URL="$url"

echo "### compile-libvlc.sh -a $arch --with-prebuilt-contribs"
start=$(date +%s)
# Started the way libvlcjni's CI starts it (its shebang decides which shell runs it)
[ -x ./buildsystem/compile-libvlc.sh ] || chmod +x ./buildsystem/compile-libvlc.sh
./buildsystem/compile-libvlc.sh -a "$arch" --with-prebuilt-contribs
echo "### the build took $(( $(date +%s) - start )) s"

libs="libvlc/jni/libs/$abi"
ls -l "$libs"
for f in libvlc.so libvlcjni.so; do
  if [ ! -f "$libs/$f" ]; then echo "the build did not make $libs/$f" >&2; exit 5; fi
  llvm-strip --strip-unneeded -o "$out/$f" "$libs/$f"
done
# The C++ runtime is the NDK's own file and is kept as it is: the published package holds it unstripped too (9,290,184 bytes for
# arm64-v8a), and stripping it would make it a different file for nothing.
if [ -f "$libs/libc++_shared.so" ]; then
  cp "$libs/libc++_shared.so" "$out/libc++_shared.so"
else
  cp "$ANDROID_NDK/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/lib/$triplet/libc++_shared.so" "$out/libc++_shared.so"
fi

{
  echo "abi:                 $abi"
  echo "built:               $(date -u +%Y-%m-%dT%H:%M:%SZ)"
  echo "NDK:                 $(grep '^Pkg.Revision' "$ANDROID_NDK/source.properties" | cut -d= -f2 | tr -d ' ')"
  echo "build took:          $(( $(date +%s) - start )) s"
  echo "prebuilt contribs:   $url"
  for f in libvlc.so libvlcjni.so libc++_shared.so; do
    echo "$f: as built $(stat -c %s "$libs/$f" 2>/dev/null || echo '?') bytes, delivered $(stat -c %s "$out/$f") bytes"
  done
} | tee "$out/info.txt"
chmod -R a+rX "$out"
echo "### done: $out"
