# yt-dlp for Android: KeyTune resolver build

A lean downstream of [hussain-najeb/youtubedl-android-next](https://github.com/hussain-najeb/youtubedl-android-next).
This is **yt-dlp, not a new extractor**. The fork keeps the upstream Kotlin Android wrapper, Python and QuickJS;
it does not bundle or initialize FFmpeg, FFprobe or Aria2. KeyTune uses its existing Media3 player and FFmpegKit
separately. The resolver does not perform local conversions or merge separate media tracks.

## Versions and origin

- Wrapper base: upstream commit `a5544068c82187a13cf197cf24225b498f955b0c`, including the v1.0.0 native runtime.
- Engine: [yt-dlp 2026.11.23](https://github.com/yt-dlp/yt-dlp/releases/tag/2026.11.23), the upstream stable release
  checked on 2026-12-05. The raw engine comes from the upstream GitHub release and is SHA-256 pinned in
  `scripts/verify-resolver.py`. Update the asset, pin and `YoutubeDL.bundledEngineVersion` together.
- Native binaries: the original wrapper's Python and QuickJS payloads. Their build recipes remain in
  [build-scripts/BUILD.md](build-scripts/BUILD.md). Those docs also describe parts of the full upstream
  distribution which are not rebuilt or packaged here.

Do not update binaries at runtime silently. For an app build, use the pinned engine and bump it through a
normal reviewed release. Service support is determined by yt-dlp and can change as the sites change.
A site can need authenticated access, particular headers, DRM or stream merging; this build is intended
for resolving accessible streams, not bypassing restrictions.

## Verify

Run `python3 scripts/verify-resolver.py` to check the engine checksum and all ELF executables and shared
objects, **including files inside the compressed Python runtime**, for each ABI. ARM64 and x86-64 require
16 KB-compatible load segments; the retained 32-bit ARM payload is checked at 4 KB. The Android CI also
checks APK ZIP alignment, boots a 16 KB emulator, verifies its page size and exercises the actual wrapper
against a local HTTP media fixture. Static checks are not a substitute for the runtime test.

Use the native modules and library as separate AARs or Gradle modules and retain native extraction
(`useLegacyPackaging = true`) for the subprocess executables as in `example-app`. No signing or publishing
is involved in the test workflow. For metadata resolution, call `YoutubeDL.initializeLib(context)` and
`YoutubeDL.getCustomInfo(request)`; the player opens the selected media URL.

This fork retains the upstream license and history.
