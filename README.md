# Darkroom Phone

An Android Camera2 camera app that develops each captured JPEG with a selected Darkroom film profile before saving it.

## Capture flow

1. Capture a JPEG using the camera interface.
2. Keep the unprocessed JPEG temporarily in the app's private cache.
3. Run the Darkroom film pipeline on a dedicated background thread at the source JPEG's full dimensions.
4. Save the developed JPEG to `DCIM/Darkroom Phone`.
5. Delete the temporary source and intermediate developed file.

The gallery therefore receives the developed image only. A processing or save failure does not publish the unprocessed capture.

## Film profiles

The app includes the 30 built-in `.film` profiles ported from the Darkroom project. The selected profile is remembered between launches. Processing runs without the legacy app's deliberate per-strip pauses; it runs off the camera UI thread and only one capture is developed at a time.

## Camera resolution

The camera uses the largest JPEG output size advertised by the selected Camera2 camera. This is not the same as the Xiaomi stock camera's proprietary high-resolution mode. On the tested Redmi Note 14 Pro+ 5G firmware, the standard third-party Camera2 path previously advertised 4080 × 3060 JPEG/RAW streams (about 12.48 MP). The app does not claim 200 MP capture.

## Build

Pushes to `feature/darkroom-phone` build a debug APK through GitHub Actions. Download the `Darkroom-Phone-debug` artifact from the completed workflow run.

## Licensing

The integrated Darkroom film-processing source and film profiles are distributed under GNU GPL version 2 or later. See [LICENSE](LICENSE).
