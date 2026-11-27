# LibRaw Android dependency

Darkroom Phone builds the native RAW decoder from [TSGames/Libraw-Android](https://github.com/TSGames/Libraw-Android), pinned to commit `acb88f7b161ed6af8bdae05ebd6285026dc4d277`.

That Android port packages LibRaw 0.22.3. The pristine upstream archive is https://github.com/LibRaw/LibRaw/archive/refs/tags/0.22.3.tar.gz with SHA-256 `789f3c33466210a1a0907f747a97c715d21bbf4af712f257fcbbd90111b227e4`.

The GitHub Actions workflow checks out the exact Android-port commit, builds its JNI library with Android NDK 29.0.13846066 for `arm64-v8a`, and packages `liblibraw.so` into the APK. JNI declarations are in `app/src/main/java/com/tssystems/Libraw.java`.

The project applies a small JNI adapter patch at build time. It exposes the 16-bit RGB output and LibRaw's FBDD noise-reduction setting. The RAW decoder enables FBDD level 1 (light reduction) before demosaicing, then returns 16-bit sRGB samples to the Darkroom film pipeline.

LibRaw is dual-licensed under LGPL-2.1 or CDDL-1.0. This project uses the LGPL-2.1 option. Upstream license and copyright notices are included in app assets. The pinned source repository contains the corresponding source and build scripts. Native-library modifications must be redistributed in compliance with LGPL-2.1, including applicable source and relinking obligations.
