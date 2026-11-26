# Darkroom Phone

An Android Camera2 camera app for Redmi devices that applies a selected Darkroom film look to every captured JPEG before saving it.

## Camera workflow

- Camera controls stay in portrait orientation while physical device rotation is tracked independently for correctly oriented captured photos.
- The live preview is a low-resolution YUV stream processed with the same Darkroom film-look engine used for final development. It is an approximation of the final image, not a pixel-identical proof; full-resolution processing and JPEG encoding can differ slightly.
- Choose one of the 30 included film profiles, then open **Adjust** to fine-tune highlight tone, shadow tone, grain, detail, halation, contrast, saturation and highlight roll-off.
- Adjustments are saved separately for each film. **Reset defaults** restores and saves that film profile's starting values.
- Select a minimum shutter speed of Auto, 1/30, 1/60, 1/125, 1/250 or 1/500 s. When the selected Camera2 camera advertises manual sensor controls, the app meters with auto exposure, caps the still exposure time at the chosen value, and raises ISO proportionally to compensate. If the required ISO exceeds the sensor's advertised maximum, the app preserves the shutter limit and reports that the ISO limit was reached; the photo may then be darker. Flash can override the minimum-shutter setting. Unsupported cameras remain in Auto exposure and show that the feature is unavailable.
- The shutter control is disabled during development so that captures are processed one at a time.

## Save behavior

1. Capture a JPEG.
2. Hold the original temporarily in the app's private cache.
3. Develop it at its original capture dimensions on a background worker.
4. Save only the developed JPEG to `DCIM/Darkroom Phone`.
5. Delete the temporary original and intermediate files.

An unprocessed source image is not added to the gallery. If development or final saving fails, the original is deleted from the temporary cache and no source image is published.

## Camera resolution

The app uses the largest JPEG stream advertised by the selected Camera2 camera. This is independent of Xiaomi's proprietary stock-camera high-resolution modes. On the tested Redmi Note 14 Pro+ 5G firmware, the standard third-party Camera2 path previously advertised 4080 × 3060 JPEG/RAW streams (about 12.48 MP). The app does not claim 200 MP capture.

## Build

Pushes to `feature/darkroom-phone` build a debug APK through GitHub Actions. Download the `Darkroom-Phone-debug` artifact from the completed workflow run.

## Licensing

The integrated Darkroom film-processing source and film profiles are distributed under GNU GPL version 2 or later. See [LICENSE](LICENSE).
