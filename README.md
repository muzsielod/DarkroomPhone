# Darkroom Phone

An Android Camera2 camera app for Redmi devices that applies a selected Darkroom film look before saving the developed photo.

## Camera workflow

- Camera controls stay in portrait orientation while physical device rotation is tracked independently for correctly oriented captured photos.
- The capture screen shows a live Camera2 preview with no film-look overlay. The preview follows portrait/landscape rotation and is framed to the camera photo's 4:3 aspect ratio, with letterboxing rather than a square crop. The selected film is applied only after capture.
- The **Gallery** control shows a thumbnail of the latest developed shot. Before the first shot it shows an empty rectangular placeholder. Tapping it opens that photo with an Android app chooser.
- Choose one of the 30 included film profiles, then open **Adjust** to fine-tune highlight tone, shadow tone, grain, detail, halation, contrast, saturation and highlight roll-off.
- Adjustments are saved separately for each film. **Reset defaults** restores and saves that film profile's starting values.
- Select a minimum shutter speed of Auto, 1/30, 1/60, 1/125, 1/250 or 1/500 s. When the selected Camera2 camera advertises manual sensor controls, the app meters with auto exposure, caps the still exposure time at the chosen value, and raises ISO proportionally to compensate. If the required ISO exceeds the sensor's advertised maximum, the app preserves the shutter limit and reports that the ISO limit was reached; the photo may then be darker. Flash can override the minimum-shutter setting. Unsupported cameras remain in Auto exposure.
- On the rear camera, the app prefers the largest advertised `RAW_SENSOR` stream. It writes a temporary DNG using Android `DngCreator`, demosaics that DNG to 16-bit-per-channel sRGB with the pinned LibRaw 0.22.3 Android build, and sends those samples through the Darkroom 16-bit film pipeline.
- If RAW capture, DNG writing or LibRaw decoding fails, the app explicitly captures a JPEG fallback and reports that fallback in the status message. Front-camera capture and cameras without a usable RAW stream use JPEG.
- The shutter control is disabled during capture and development so that captures are processed one at a time.

## Capture modes

Choose **Capture Mode** in Settings. Normal is the default: Darkroom Phone captures a DNG through Camera2 where RAW is available, then demosaics and develops it with the selected film. High Res launches Xiaomi's stock Camera app with a temporary output JPEG. In Xiaomi Camera, select **200 MP / Ultra HD** and take the photo; Darkroom Phone then receives the JPEG, verifies that it is at least 150 MP, downsamples it to approximately 50 MP and applies the selected film. The mode choice is remembered between launches.

The 200 MP mode selection itself is not controlled by a public Android API, so the user must select 200 MP / Ultra HD in Xiaomi Camera. If the stock camera returns a normal-resolution JPEG, Darkroom Phone rejects it rather than treating it as a High Res capture.

For source JPEGs of at least 150 MP, the processing pipeline reduces each dimension by 2 using strip-based 2×2 area resampling in linear light. For the tested 16,320 × 12,240 Xiaomi JPEG, the developed output is 8,160 × 6,120 (about 49.94 MP). This is a true 75% reduction in total pixel count, not the existing half-total-pixel export mode.

## Developed output formats

Choose **Output Format** in Settings. JPEG (8-bit) is the default. HEIF is offered only when Android reports an HEVC Main 10 encoder that accepts P010 input; the capture-time encoder check also verifies support for the actual image dimensions. Linear DNG is a developed three-channel `LinearRaw` DNG in linear-light sRGB, not the untouched Bayer sensor capture. Both non-JPEG formats require a successful rear-camera RAW capture. If HEIF encoding is unavailable or fails, Darkroom Phone reuses the already-decoded RAW pixels to save an explicitly reported JPEG fallback; if RAW capture/decoding itself fails, it captures a JPEG fallback. Linear DNG is not silently replaced with JPEG. Files always use the extension and MIME type matching the actual encoded format. High Res mode uses Xiaomi Camera directly and therefore remains JPEG-only.

## Save behavior

1. Frame the shot in the live camera preview and tap Darkroom Phone's shutter. Normal captures through Camera2; High Res hands off to Xiaomi Camera for a 200 MP JPEG.
2. Keep the DNG, decoded intermediate and/or imported source temporarily in the app's private cache.
3. Develop on a background worker. The rear RAW path keeps 16-bit sRGB samples through the film effects. JPEG output is encoded at 8-bit; HEIF output uses a verified HEVC Main 10 encoder with P010 input; Linear DNG output writes 16-bit linear-light sRGB samples with DNG LinearRaw metadata.
4. Save only the selected developed output to `DCIM/Darkroom Phone`.
5. Delete temporary DNG, source and intermediate files.

An unprocessed source image is not added to the gallery. If development or final saving fails, no source image is published.

## Camera resolution and current limits

The Normal mode uses standard Camera2 streams. On the tested Redmi Note 14 Pro+ 5G firmware, the rear camera advertises 4080 × 3060 RAW_SENSOR (about 12.48 MP), with no 50 MP RAW stream or public ultra-high-resolution sensor capability. High Res therefore delegates capture to Xiaomi's stock Camera app; Darkroom Phone does not claim to control the vendor's 200 MP mode selection.

## Build

Pushes to `feature/darkroom-phone` build a debug APK through GitHub Actions. The workflow builds the pinned LibRaw JNI library for `arm64-v8a` with Android NDK 29.0.13846066, then packages it with the app. Download the `Darkroom-Phone-debug` artifact from the completed workflow run.

## Licensing

The integrated Darkroom film-processing source and film profiles are distributed under GNU GPL version 2 or later. See [LICENSE](LICENSE). LibRaw is dual-licensed; this build uses its LGPL-2.1 option. Its Android port statically links the Independent JPEG Group's JPEG software; this software is based in part on the work of the Independent JPEG Group. LibRaw, IJG and copyright/license notices are included in app assets, and the Android port source is pinned and documented in [third_party/LibRaw/README.md](third_party/LibRaw/README.md).
