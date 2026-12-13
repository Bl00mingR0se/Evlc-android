#!/usr/bin/env bash
# Fetches the sources of the libvlc rebuild and puts the patches on VLC.
#
#   prepare-sources.sh <work folder> <plain|patched>
#
#   plain    VLC as the published package was built: the commit that libvlcjni pins, with the six patches of libvlcjni itself
#            (this is what libvlcjni's own buildsystem/get-vlc.sh does).
#   patched  the same, and then the E-VLC series: the patch files of libvlc-build/patches/vlc, in the order of their names.
#
# Environment (the workflow sets all of them; these are the defaults):
#   LIBVLCJNI_URL     https://code.videolan.org/videolan/libvlcjni.git
#   LIBVLCJNI_COMMIT  the libvlcjni commit that the package was built from (its res/values/values.xml says a8d53a9)
#   VLC_MIRROR        https://github.com/videolan/vlc.git, VideoLAN's mirror of VLC (the same commit hashes as code.videolan.org)
#
# The VLC commit is not chosen here: it is the one that buildsystem/get-vlc.sh of that libvlcjni commit pins
# (VLC_TESTED_HASH). Every commit that "git am" makes gets the same author, the same committer and the same date whatever the
# machine and the day, so the VLC revision of the result is the same in every job of a run, and in the next run.
#
# It writes <work folder>/info/sources.txt, and leaves libvlcjni with VLC in its folder vlc/, where compile-libvlc.sh looks.
set -euo pipefail

work="${1:?work folder}"
variant="${2:?plain or patched}"
case "$variant" in plain | patched) ;; *) echo "variant must be plain or patched, not '$variant'" >&2; exit 2 ;; esac

here="$(cd "$(dirname "$0")" && pwd)"
LIBVLCJNI_URL="${LIBVLCJNI_URL:-https://code.videolan.org/videolan/libvlcjni.git}"
LIBVLCJNI_COMMIT="${LIBVLCJNI_COMMIT:?the libvlcjni commit}"
VLC_MIRROR="${VLC_MIRROR:-https://github.com/videolan/vlc.git}"

# code.videolan.org and GitHub answer "429" or hang up now and then: a few rounds, growing waits. A failed clone leaves a
# half-made folder behind, so every round starts with an empty place.
clone() {
  local url="$1" dest="$2" n
  shift 2
  for n in 1 2 3 4; do
    rm -rf "$dest"
    git clone --quiet "$@" "$url" "$dest" && return 0
    echo "  (attempt $n of the clone of $url failed)" >&2
    sleep $((n * 20))
  done
  return 1
}

mkdir -p "$work/info"
rm -rf "$work/libvlcjni"
echo "### libvlcjni $LIBVLCJNI_COMMIT"
clone "$LIBVLCJNI_URL" "$work/libvlcjni"
git -C "$work/libvlcjni" checkout --quiet "$LIBVLCJNI_COMMIT"

pin="$(sed -n 's/^VLC_TESTED_HASH=//p' "$work/libvlcjni/buildsystem/get-vlc.sh" | head -n 1)"
if [ -z "$pin" ]; then echo "no VLC_TESTED_HASH in buildsystem/get-vlc.sh of libvlcjni" >&2; exit 3; fi
echo "### VLC $pin (pinned by libvlcjni)"
# History without file contents: the version string of VLC counts the commits since the tag (git describe), and the checkout
# below fetches the files of the one commit.
clone "$VLC_MIRROR" "$work/libvlcjni/vlc" --filter=blob:none --no-checkout
vlc="$work/libvlcjni/vlc"
for n in 1 2 3 4; do
  git -C "$vlc" checkout --quiet "$pin" && break
  [ "$n" -lt 4 ] || { echo "the checkout of VLC $pin failed" >&2; exit 3; }
  echo "  (attempt $n of the checkout failed)" >&2
  sleep $((n * 20))
done
git -C "$vlc" describe --tags --long > "$work/info/vlc-describe-base.txt"

export GIT_COMMITTER_NAME="E-VLC build"
export GIT_COMMITTER_EMAIL="noreply@evlc.invalid"
export GIT_COMMITTER_DATE="2026-06-10T00:00:00+0000"
git -C "$vlc" config user.name "$GIT_COMMITTER_NAME"
git -C "$vlc" config user.email "$GIT_COMMITTER_EMAIL"

echo "### the six patches of libvlcjni"
for p in "$work"/libvlcjni/libvlc/patches/*.patch; do
  echo "  $(basename "$p")"
  git -C "$vlc" am --quiet --message-id "$p"
done
git -C "$vlc" rev-parse HEAD > "$work/info/vlc-head-libvlcjni.txt"

applied=""
if [ "$variant" = patched ]; then
  echo "### the E-VLC patches"
  for p in "$here"/patches/vlc/*.patch; do
    echo "  $(basename "$p")"
    git -C "$vlc" am --quiet "$p"
    applied="$applied $(basename "$p")"
  done
fi

{
  echo "variant:            $variant"
  echo "libvlcjni:          $(git -C "$work/libvlcjni" rev-parse HEAD)  ($(git -C "$work/libvlcjni" log -1 --format=%s))"
  echo "VLC base commit:    $pin"
  echo "VLC head:           $(git -C "$vlc" rev-parse HEAD)"
  echo "VLC head (short):   $(git -C "$vlc" rev-parse --short=10 HEAD)"
  echo "VLC describe:       $(git -C "$vlc" describe --tags --long)"
  echo "contrib commit:     $(git -C "$vlc" rev-list -1 HEAD -- extras/tools contrib extras/ci)"
  echo "commits on top:     $(git -C "$vlc" rev-list --count "$pin"..HEAD)"
  git -C "$vlc" log --format='  %h %an: %s' "$pin"..HEAD
  echo "files changed against the base:"
  git -C "$vlc" diff --stat "$pin" HEAD | sed 's/^/  /'
} | tee "$work/info/sources.txt"
git -C "$vlc" rev-parse --short=10 HEAD > "$work/info/vlc-revision.txt"
