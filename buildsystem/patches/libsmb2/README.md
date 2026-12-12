# libsmb2: wrong NTLMv2 timestamp on 32-bit devices

SMB logins (NTLMv2) from a 32-bit build (armeabi-v7a, x86) send a wrong timestamp, and a server that checks it
refuses valid credentials. The bug is in libsmb2 (the SMB client inside libvlc), not in the Kotlin code of the app,
and it is reported in VLC for Android as issue 3392.

## What is wrong

`smb2_timeval_to_win()` returned a `time_t` (32 bits on a 32-bit device) and did its multiplication by 10000000 in
32 bits, so the Windows time that goes into the NTLMv2 blob wrapped around. This is what the library that the app
uses today does (`libvlc-all` 4.0.0-eap29, read in the disassembly):

* `jni/armeabi-v7a/libvlc.so`: `muls r0, r2, r0` (32-bit multiply of `tv_sec` by 0x989680), then only the low 32 bits
  of the epoch constant (0xD53E8000) are added, and the result is returned in r0 alone.
* `jni/x86/libvlc.so`: `imull $0x989680, (%eax), %ecx` and `addl $0xd53e8000, %eax`, result in eax alone.
* `jni/x86_64/libvlc.so` builds the whole 64-bit constant, and a 64-bit device has a 64-bit `time_t`
  (`jni/arm64-v8a`): they are not affected.

## The fix

Upstream libsmb2 commit 9119f85 ("Fix issue #404: smb2_timeval_to_win return type too small on 32bit systems", by
Matthew Allen): `smb2_timeval_to_win()` returns a `uint64_t`, casts `tv_sec` to 64 bits before the multiplication, and
the two variables of `lib/ntlmssp.c` that hold the result are `uint64_t` too. It is in libsmb2 7.0.0. It is not in
6.3.1 or 6.3.2.

`0001-Fix-issue-404-smb2_timeval_to_win-return-type-too-small.patch` is that commit, moved onto libsmb2 6.3.1 (it
applies to a clean 6.3.1 tree with `git am` or `patch -p1`, checked). libsmb2 is under the LGPL 2.1 or later.

## Not applied by the build of this app

The app takes libvlc as a package that is already built, and libsmb2 is inside it, so the fix cannot be made by a
change of the Kotlin code, and building the APK does not use this patch. It takes a libvlc that is built again:

* Use a libvlc built from a VLC that has libsmb2 7.0.0 in `contrib/src/smb2/rules.mak` (VLC master has it since
  November 2026), or
* build libvlc with the patch: copy the file into `vlc/contrib/src/smb2/` and add `$(APPLY) $(SRC)/smb2/0001-Fix-issue-404-smb2_timeval_to_win-return-type-too-small.patch`
  after `$(UNPACK)` in the `smb2:` rule of its `rules.mak`.

Until then, a 32-bit-only device may fail to log in to an SMB server that checks the timestamp, whereas a 64-bit
device (every recent phone) is not affected.
