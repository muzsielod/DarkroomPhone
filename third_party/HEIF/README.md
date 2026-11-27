# Native 10-bit HEIF encoder

Darkroom Phone builds a native HEIC writer for `arm64-v8a` using these pinned sources:

- x265 4.3, repository `Multicorewareinc/x265`, commit `e9b88125dc21393b3fd8d68e98083bdfb89778a`. It is built with `HIGH_BIT_DEPTH=ON`, `MAIN12=OFF` and `EXPORT_C_API=ON`, producing a 10-bit Main 10 encoder.
- libheif 1.23.7, repository `strukturag/libheif`, commit `12a259a5882dd99d45ec5fc77e296a3b620d1e2e`. It is built as a static library with its x265 backend compiled in (not loaded as a plugin), and all unused codec backends disabled.

The GitHub Actions workflow cross-compiles both dependencies with Android NDK 29.0.13846066 for Android API 26 and packages the JNI bridge as `libdarkroom_heif.so`. The bridge is implemented in `app/src/main/cpp/native_heif10.cpp` and exposed to Java by `org.darkroom.Heif10Writer`.

The film pipeline supplies processed, interleaved RGB16 sRGB strips. The native writer converts them into full-range BT.709 YCbCr 4:2:0 using 10-bit samples stored in 16-bit words, then asks libheif/x265 to encode a single-image HEIC file. No resize or crop is applied: the 4080 × 3060 RAW-developed source remains 4080 × 3060 in the HEIC output. x265 is configured with the `ultrafast` preset, `grain` tune and quality 92. Software encoding is compute intensive; actual encode time, heat and battery use must be evaluated on the target phone.

Licensing:
- x265 is GPL-2.0-or-later; its upstream GPL notice and licence text are shipped in app assets.
- libheif is LGPL-3.0-or-later; its upstream licence text is shipped in app assets.
- This Darkroom Phone release uses GPL-3.0-or-later for the application's own code so the bundled native HEIF implementation can be distributed consistently.

To reproduce the native build, use the same pinned commits and the CMake options in `.github/workflows/build.yml`.