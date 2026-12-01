# Darkroom Phone

An Android Camera2 camera app for Redmi devices. It captures a sensor DNG, denoises and develops it through the existing Darkroom film pipeline, then saves one final JPEG.

## Standard capture workflow

1. Frame the shot in the live Camera2 preview and tap the shutter once.
2. Capture one rear-camera `RAW_SENSOR` frame and wrap it as a temporary DNG with Android `DngCreator`.
3. Run LibRaw FBDD light noise reduction before demosaicing, then develop to 16-bit-per-channel sRGB.
4. Apply the selected Darkroom film profile in the 16-bit film pipeline. Chroma noise is also reduced during film processing; synthetic grain has been made substantially more restrained.
5. Encode and save one final JPEG at quality 100 in `DCIM/Darkroom Phone`.

The temporary DNG and decoded working buffers are kept out of the gallery and deleted after processing. There is no JPEG capture fallback: if RAW capture or development fails, the app reports the error and does not trigger another exposure. The shutter stays disabled while a capture is being developed.

## Camera and film controls

- The camera screen has one standard RAW capture path. There is no capture-mode selector or output-format selector.
- Choose one of the 30 included film profiles. Film profiles and their colour rendering remain in the existing `FilmLook16` processing path.
- **Adjust** contains the per-film highlight tone, shadow tone, grain, detail, halation, contrast, saturation and highlight roll-off controls. Changes are saved separately for each film; **Reset defaults** restores that film's profile defaults.
- **Shutter** allows Auto or a minimum shutter speed. Where supported by Camera2 manual sensor controls, the app meters with auto exposure, caps the still exposure time at the chosen value and raises ISO proportionally. Flash can override the minimum-shutter setting.

## JPEG output

The output is always JPEG. The encoder uses its maximum quality setting (100); this is the highest-quality lossy JPEG mode, not mathematically lossless compression. The film processing remains 16-bit until final JPEG encoding.

## Camera limits

The app requires a rear camera that advertises a usable `RAW_SENSOR` stream. On the tested Redmi Note 14 Pro+ 5G firmware, the rear camera advertises 4080 Ã— 3060 RAW_SENSOR (about 12.48 MP). If a camera does not provide RAW, Darkroom Phone reports that RAW capture is unavailable rather than silently switching to a different capture pipeline.

## Build

Pushes to `main` and pull requests targeting `main` build a debug APK through GitHub Actions. The workflow builds the pinned LibRaw JNI library for `arm64-v8a` with Android NDK 29.0.13846066, applies the JNI adapters for 16-bit RGB and FBDD denoising, then runs `gradle assembleDebug`. Download the `Darkroom-Phone-debug` artifact from the completed workflow run.

## Licensing

Darkroom Phone's application code and film profiles are distributed under GNU GPL version 3 or later. See [LICENSE](LICENSE). LibRaw is dual-licensed; this build uses its LGPL-2.1 option. Its Android port statically links Independent JPEG Group software; the required IJG notice is retained. LibRaw and IJG licence/copyright notices remain in app assets, and the Android port source is pinned and documented in [third_party/LibRaw/README.md](third_party/LibRaw/README.md).

## Disclaimer

**Development status and validation.** Darkroom Phone is in development and has only been exercised on specific Android devices and camera implementations. Camera2 capabilities, RAW_SENSOR availability, DNG decoding, HEIF encoding, high-resolution hand-off, and vendor camera behaviour vary by model and firmware; support on a device is not guaranteed merely because Android exposes a camera API.

**Device, battery, and photo safety.** RAW processing, high-resolution images, and software HEIF encoding can consume substantial CPU time, memory, storage, and battery, and may cause a device to become warm. Monitor the phone during testing, stop if it overheats or behaves abnormally, maintain free storage, and preserve original photographs. Check the actual output format and resolution rather than assuming a requested capture mode succeeded; fallback behaviour may produce a different format than expected.

**No warranty or liability.** This software is provided â€œAS ISâ€, without warranties or guarantees of any kind. To the fullest extent permitted by applicable law, the author and contributors disclaim responsibility and liability for loss or damage arising from installation, use, misuse, failure, or inability to operate, including damage to phones, camera hardware, batteries, storage, photographs, data, or other products. Nothing in this notice excludes liability that cannot lawfully be excluded.

**Reuse and licensing.** This repository's existing `LICENSE` remains in force. Reuse, modification, and redistribution must also comply with the licenses and notices for bundled third-party components, including the `third_party` material. Retain all required notices and verify license compatibility before redistributing builds or source.
