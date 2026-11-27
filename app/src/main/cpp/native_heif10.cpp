/*
 * Darkroom Phone native HEIF writer.
 * Copyright (C) 2026 Darkroom contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 *
 * Uses libheif (LGPL-3.0-or-later) with its built-in x265 HEVC Main 10 encoder
 * (GPL-2.0-or-later). Input RGB16 rows are converted to full-range BT.709
 * YCbCr 4:2:0 10-bit and written as a single-image HEIC file.
 */
#include <jni.h>
#include <libheif/heif.h>
#include <x265.h>

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <exception>
#include <memory>
#include <new>
#include <string>
#include <vector>

namespace {

constexpr int kBitDepth = 10;
constexpr int kMaxSample = (1 << kBitDepth) - 1;

struct Writer {
    std::string path;
    int width = 0;
    int height = 0;
    int nextRow = 0;

    heif_context* context = nullptr;
    heif_image* image = nullptr;
    heif_encoder* encoder = nullptr;

    uint8_t* yPlane = nullptr;
    uint8_t* cbPlane = nullptr;
    uint8_t* crPlane = nullptr;
    size_t yStride = 0;
    size_t cbStride = 0;
    size_t crStride = 0;

    std::vector<uint16_t> row0U;
    std::vector<uint16_t> row0V;
    std::vector<uint16_t> row1U;
    std::vector<uint16_t> row1V;

    ~Writer() {
        if (encoder) heif_encoder_release(encoder);
        if (image) heif_image_release(image);
        if (context) heif_context_free(context);
    }
};

const std::array<uint16_t, 65536>& srgbToBt709() {
    static const std::array<uint16_t, 65536> table = [] {
        std::array<uint16_t, 65536> values{};
        for (size_t i = 0; i < values.size(); ++i) {
            const double s = static_cast<double>(i) / 65535.0;
            const double linear = s <= 0.04045
                    ? s / 12.92
                    : std::pow((s + 0.055) / 1.055, 2.4);
            const double video = linear < 0.018
                    ? 4.5 * linear
                    : 1.099 * std::pow(linear, 0.45) - 0.099;
            values[i] = static_cast<uint16_t>(
                    std::clamp(static_cast<int>(std::lround(video * kMaxSample)), 0, kMaxSample));
        }
        return values;
    }();
    return table;
}

inline uint16_t clamp10(double value) {
    return static_cast<uint16_t>(std::clamp(
            static_cast<int>(std::lround(value)), 0, kMaxSample));
}

std::string errorMessage(const char* operation, const heif_error& error) {
    std::string result(operation);
    result += ": ";
    result += (error.message && error.message[0]) ? error.message : "unknown libheif error";
    result += " (code ";
    result += std::to_string(static_cast<int>(error.code));
    result += ", subcode ";
    result += std::to_string(static_cast<int>(error.subcode));
    result += ")";
    return result;
}

void throwIOException(JNIEnv* env, const std::string& message) {
    jclass exceptionClass = env->FindClass("java/io/IOException");
    if (exceptionClass) env->ThrowNew(exceptionClass, message.c_str());
}

jstring makeError(JNIEnv* env, const std::string& message) {
    return env->NewStringUTF(message.c_str());
}

Writer* fromHandle(jlong handle) {
    return reinterpret_cast<Writer*>(static_cast<intptr_t>(handle));
}

bool initializeImage(Writer* writer, std::string& error) {
    heif_error result = heif_image_create(
            writer->width, writer->height,
            heif_colorspace_YCbCr, heif_chroma_420, &writer->image);
    if (result.code != heif_error_Ok) {
        error = errorMessage("Could not create HEIF image", result);
        return false;
    }

    result = heif_image_add_plane(writer->image, heif_channel_Y,
            writer->width, writer->height, kBitDepth);
    if (result.code != heif_error_Ok) {
        error = errorMessage("Could not allocate HEIF luma plane", result);
        return false;
    }
    result = heif_image_add_plane(writer->image, heif_channel_Cb,
            writer->width / 2, writer->height / 2, kBitDepth);
    if (result.code != heif_error_Ok) {
        error = errorMessage("Could not allocate HEIF Cb plane", result);
        return false;
    }
    result = heif_image_add_plane(writer->image, heif_channel_Cr,
            writer->width / 2, writer->height / 2, kBitDepth);
    if (result.code != heif_error_Ok) {
        error = errorMessage("Could not allocate HEIF Cr plane", result);
        return false;
    }

    writer->yPlane = heif_image_get_plane2(writer->image, heif_channel_Y, &writer->yStride);
    writer->cbPlane = heif_image_get_plane2(writer->image, heif_channel_Cb, &writer->cbStride);
    writer->crPlane = heif_image_get_plane2(writer->image, heif_channel_Cr, &writer->crStride);
    if (!writer->yPlane || !writer->cbPlane || !writer->crPlane
            || writer->yStride < static_cast<size_t>(writer->width) * 2
            || writer->cbStride < static_cast<size_t>(writer->width)
            || writer->crStride < static_cast<size_t>(writer->width)) {
        error = "libheif returned invalid 10-bit YCbCr plane buffers";
        return false;
    }

    heif_color_profile_nclx* nclx = heif_nclx_color_profile_alloc();
    if (!nclx) {
        error = "Could not allocate HEIF BT.709 color profile";
        return false;
    }
    nclx->color_primaries = heif_color_primaries_ITU_R_BT_709_5;
    nclx->transfer_characteristics = heif_transfer_characteristic_ITU_R_BT_709_5;
    nclx->matrix_coefficients = heif_matrix_coefficients_ITU_R_BT_709_5;
    nclx->full_range_flag = 1;
    result = heif_image_set_nclx_color_profile(writer->image, nclx);
    heif_nclx_color_profile_free(nclx);
    if (result.code != heif_error_Ok) {
        error = errorMessage("Could not set HEIF BT.709 color profile", result);
        return false;
    }

    writer->row0U.resize(writer->width);
    writer->row0V.resize(writer->width);
    writer->row1U.resize(writer->width);
    writer->row1V.resize(writer->width);
    return true;
}

bool initializeEncoder(Writer* writer, std::string& error) {
    const heif_encoder_descriptor* descriptors[8] = {};
    const int count = heif_get_encoder_descriptors(
            heif_compression_HEVC, "x265", descriptors, 8);
    if (count < 1 || !descriptors[0]) {
        error = "The bundled libheif build does not expose its x265 HEVC encoder";
        return false;
    }

    heif_error result = heif_context_get_encoder(
            writer->context, descriptors[0], &writer->encoder);
    if (result.code != heif_error_Ok) {
        error = errorMessage("Could not initialize x265 encoder", result);
        return false;
    }

    result = heif_encoder_set_parameter_string(writer->encoder, "preset", "ultrafast");
    if (result.code != heif_error_Ok) {
        error = errorMessage("Could not set x265 speed preset", result);
        return false;
    }
    result = heif_encoder_set_parameter_string(writer->encoder, "tune", "grain");
    if (result.code != heif_error_Ok) {
        error = errorMessage("Could not set x265 film-grain tune", result);
        return false;
    }
    result = heif_encoder_set_lossy_quality(writer->encoder, 92);
    if (result.code != heif_error_Ok) {
        error = errorMessage("Could not set x265 image quality", result);
        return false;
    }
    return true;
}

} // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_org_darkroom_Heif10Writer_nativeIsAvailable(JNIEnv*, jclass) {
    if (x265_api_get(kBitDepth) == nullptr) return JNI_FALSE;
    const heif_encoder_descriptor* descriptors[4] = {};
    return heif_get_encoder_descriptors(
            heif_compression_HEVC, "x265", descriptors, 4) > 0
            ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jlong JNICALL
Java_org_darkroom_Heif10Writer_nativeCreate(
        JNIEnv* env, jclass, jstring outputPath, jint width, jint height) {
    if (!outputPath || width < 16 || height < 16 || (width & 1) || (height & 1)) {
        throwIOException(env, "HEIF 10-bit requires an even image size of at least 16x16");
        return 0;
    }
    if (x265_api_get(kBitDepth) == nullptr) {
        throwIOException(env, "The bundled x265 library does not provide a 10-bit encoder");
        return 0;
    }

    const char* pathChars = env->GetStringUTFChars(outputPath, nullptr);
    if (!pathChars) return 0;

    std::unique_ptr<Writer> writer(new (std::nothrow) Writer());
    if (!writer) {
        env->ReleaseStringUTFChars(outputPath, pathChars);
        throwIOException(env, "Not enough native memory to initialize HEIF encoding");
        return 0;
    }

    try {
        writer->path.assign(pathChars);
    } catch (const std::exception& exception) {
        env->ReleaseStringUTFChars(outputPath, pathChars);
        throwIOException(env, std::string("Could not store HEIF output path: ") + exception.what());
        return 0;
    }
    writer->width = width;
    writer->height = height;
    env->ReleaseStringUTFChars(outputPath, pathChars);

    try {
        writer->context = heif_context_alloc();
        if (!writer->context) {
            throwIOException(env, "Could not allocate HEIF container context");
            return 0;
        }

        std::string error;
        if (!initializeImage(writer.get(), error) || !initializeEncoder(writer.get(), error)) {
            throwIOException(env, error);
            return 0;
        }
    } catch (const std::bad_alloc&) {
        throwIOException(env, "Not enough native memory to prepare a full-resolution HEIF image");
        return 0;
    } catch (const std::exception& exception) {
        throwIOException(env, std::string("HEIF initialization failed: ") + exception.what());
        return 0;
    }

    return static_cast<jlong>(reinterpret_cast<intptr_t>(writer.release()));
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_darkroom_Heif10Writer_nativeWriteRows(
        JNIEnv* env, jclass, jlong handle, jshortArray rgbArray,
        jint offset, jint rows, jint y0) {
    Writer* writer = fromHandle(handle);
    if (!writer || !rgbArray || rows <= 0 || (rows & 1)
            || y0 != writer->nextRow || (y0 & 1)
            || y0 + rows > writer->height || offset < 0) {
        return makeError(env, "Invalid or out-of-order HEIF RGB16 rows");
    }

    const jsize arrayLength = env->GetArrayLength(rgbArray);
    const int64_t needed = static_cast<int64_t>(rows) * writer->width * 3;
    if (needed < 0 || static_cast<int64_t>(offset) + needed > arrayLength) {
        return makeError(env, "HEIF RGB16 row buffer is too small");
    }

    jshort* samples = env->GetShortArrayElements(rgbArray, nullptr);
    if (!samples) return makeError(env, "Could not access HEIF RGB16 row buffer");

    const auto& transfer = srgbToBt709();
    const int width = writer->width;

    for (int localY = 0; localY < rows; localY += 2) {
        const int y = y0 + localY;
        uint16_t* outY0 = reinterpret_cast<uint16_t*>(writer->yPlane
                + static_cast<size_t>(y) * writer->yStride);
        uint16_t* outY1 = reinterpret_cast<uint16_t*>(writer->yPlane
                + static_cast<size_t>(y + 1) * writer->yStride);

        const int row0Offset = offset + localY * width * 3;
        const int row1Offset = row0Offset + width * 3;

        for (int x = 0; x < width; ++x) {
            const int p0 = row0Offset + x * 3;
            const int p1 = row1Offset + x * 3;

            const int r0 = transfer[static_cast<uint16_t>(samples[p0])];
            const int g0 = transfer[static_cast<uint16_t>(samples[p0 + 1])];
            const int b0 = transfer[static_cast<uint16_t>(samples[p0 + 2])];
            const double luma0 = 0.2126 * r0 + 0.7152 * g0 + 0.0722 * b0;
            outY0[x] = clamp10(luma0);
            writer->row0U[x] = clamp10(512.0 + (b0 - luma0) / 1.8556);
            writer->row0V[x] = clamp10(512.0 + (r0 - luma0) / 1.5748);

            const int r1 = transfer[static_cast<uint16_t>(samples[p1])];
            const int g1 = transfer[static_cast<uint16_t>(samples[p1 + 1])];
            const int b1 = transfer[static_cast<uint16_t>(samples[p1 + 2])];
            const double luma1 = 0.2126 * r1 + 0.7152 * g1 + 0.0722 * b1;
            outY1[x] = clamp10(luma1);
            writer->row1U[x] = clamp10(512.0 + (b1 - luma1) / 1.8556);
            writer->row1V[x] = clamp10(512.0 + (r1 - luma1) / 1.5748);
        }

        uint16_t* outCb = reinterpret_cast<uint16_t*>(writer->cbPlane
                + static_cast<size_t>(y / 2) * writer->cbStride);
        uint16_t* outCr = reinterpret_cast<uint16_t*>(writer->crPlane
                + static_cast<size_t>(y / 2) * writer->crStride);
        for (int x = 0; x < width; x += 2) {
            const int cb = (writer->row0U[x] + writer->row0U[x + 1]
                    + writer->row1U[x] + writer->row1U[x + 1] + 2) >> 2;
            const int cr = (writer->row0V[x] + writer->row0V[x + 1]
                    + writer->row1V[x] + writer->row1V[x + 1] + 2) >> 2;
            outCb[x / 2] = static_cast<uint16_t>(cb);
            outCr[x / 2] = static_cast<uint16_t>(cr);
        }
    }

    env->ReleaseShortArrayElements(rgbArray, samples, JNI_ABORT);
    writer->nextRow += rows;
    return nullptr;
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_darkroom_Heif10Writer_nativeFinish(JNIEnv* env, jclass, jlong handle) {
    Writer* writer = fromHandle(handle);
    if (!writer) return makeError(env, "HEIF writer is not initialized");
    if (writer->nextRow != writer->height) {
        return makeError(env, "HEIF input is incomplete");
    }

    heif_image_handle* encodedHandle = nullptr;
    heif_error result = heif_context_encode_image(
            writer->context, writer->image, writer->encoder, nullptr, &encodedHandle);
    if (result.code != heif_error_Ok) {
        return makeError(env, errorMessage("x265 Main 10 image encoding failed", result));
    }

    result = heif_context_write_to_file(writer->context, writer->path.c_str());
    if (encodedHandle) heif_image_handle_release(encodedHandle);
    if (result.code != heif_error_Ok) {
        return makeError(env, errorMessage("Could not write HEIC container", result));
    }
    return nullptr;
}

extern "C" JNIEXPORT void JNICALL
Java_org_darkroom_Heif10Writer_nativeDestroy(JNIEnv*, jclass, jlong handle) {
    delete fromHandle(handle);
}
