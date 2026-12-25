#include "ktx_engine_registry.h"
#include "ktx_vk_shared_device.h"
#include "ktx_zstd_file.h"

#include <android/log.h>
#include <android/native_window_jni.h>
#include <jni.h>
#include <zstd.h>

#include <errno.h>
#include <stdio.h>
#include <string.h>

#define KTX_JNI_LOG_TAG "KtxAnimJni"
#define KTX_JNI_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, KTX_JNI_LOG_TAG, __VA_ARGS__)

struct cancellation {
    JNIEnv *env;
    jobject thread;
    jmethodID interrupted;
};

static bool thread_cancelled(void *value) {
    struct cancellation *state = value;
    JNIEnv *env = state->env;
    return (*env)->CallBooleanMethod(env, state->thread, state->interrupted) == JNI_TRUE ||
           (*env)->ExceptionCheck(env);
}

static jboolean decompressZstdFile(
        JNIEnv *env, jint inputFd, jlong offset, jlong compressedLength,
        jint outputFd, jlong decodedLength, jlong prefixLength) {
    jclass threadClass = (*env)->FindClass(env, "java/lang/Thread");
    if (!threadClass) return JNI_FALSE;
    bool ok = false;
    jobject thread = NULL;
    jmethodID current = (*env)->GetStaticMethodID(env, threadClass, "currentThread", "()Ljava/lang/Thread;");
    if (!current) goto done;
    jmethodID interrupted = (*env)->GetMethodID(env, threadClass, "isInterrupted", "()Z");
    if (!interrupted) goto done;
    thread = (*env)->CallStaticObjectMethod(env, threadClass, current);
    if (!thread || (*env)->ExceptionCheck(env)) goto done;
    struct cancellation cancellation = {env, thread, interrupted};
    ok = ktx_decode_zstd_to_file(inputFd, offset, compressedLength, outputFd, decodedLength,
                                 thread_cancelled, &cancellation, prefixLength);

done:
    if (thread) (*env)->DeleteLocalRef(env, thread);
    (*env)->DeleteLocalRef(env, threadClass);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_zxhhyj_kap_android_KtxNative_nativeDecompressZstdToFile(
        JNIEnv *env, jobject object, jint inputFd, jlong offset, jlong compressedLength,
        jint outputFd, jlong decodedLength) {
    (void)object;
    return decompressZstdFile(env, inputFd, offset, compressedLength, outputFd, decodedLength, 0);
}

JNIEXPORT jboolean JNICALL
Java_com_zxhhyj_kap_android_KtxNative_nativeDecompressZstdPrefix(
        JNIEnv *env, jobject object, jint inputFd, jlong offset, jlong compressedLength,
        jint outputFd, jlong decodedLength, jlong prefixLength) {
    (void)object;
    if (prefixLength <= 0) return JNI_FALSE;
    return decompressZstdFile(env, inputFd, offset, compressedLength, outputFd,
                              decodedLength, prefixLength);
}

JNIEXPORT void JNICALL
Java_com_zxhhyj_kap_android_KtxNative_nativePrewarm(JNIEnv *env, jobject object) {
    (void)env;
    (void)object;
    ktx_shared_device_prewarm();
}

JNIEXPORT void JNICALL
Java_com_zxhhyj_kap_android_KtxNative_nativeSetNarrowTeardown(
        JNIEnv *env, jobject object, jlong handle, jboolean enabled) {
    (void)env;
    (void)object;
    ktx_engine_ref *ref;
    ktx_engine *engine = ktx_engine_registry_acquire(handle, &ref);
    if (engine) ktx_engine_set_narrow_teardown(engine, enabled == JNI_TRUE);
    ktx_engine_ref_release(ref);
}

JNIEXPORT jboolean JNICALL
Java_com_zxhhyj_kap_android_KtxNative_nativeSetHueRows(
        JNIEnv *env, jobject object, jlong handle, jfloatArray rows) {
    (void)object;
    ktx_engine_ref *ref;
    ktx_engine *engine = ktx_engine_registry_acquire(handle, &ref);
    bool ok = false;
    if (engine && rows && (*env)->GetArrayLength(env, rows) == 12) {
        jfloat values[12];
        (*env)->GetFloatArrayRegion(env, rows, 0, 12, values);
        if (!(*env)->ExceptionCheck(env)) ok = ktx_engine_set_hue_rows(engine, values, 12);
    }
    ktx_engine_ref_release(ref);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_zxhhyj_kap_android_KtxNative_nativeSetTextureArrayFile(
        JNIEnv *env, jobject object, jlong handle, jint format, jint width, jint height,
        jint layers, jint fd, jlong offset, jint length) {
    (void)env;
    (void)object;
    ktx_engine_ref *ref;
    ktx_engine *engine = ktx_engine_registry_acquire(handle, &ref);
    bool ok = engine && width > 0 && height > 0 && layers > 0 && fd >= 0 && offset >= 0 && length > 0 &&
              ktx_engine_set_texture_array_file(engine, (uint32_t)format, (uint32_t)width,
                                                (uint32_t)height, (uint32_t)layers, fd, offset,
                                                (size_t)length);
    ktx_engine_ref_release(ref);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_zxhhyj_kap_android_KtxNative_nativeSetImmutableTextureArrayFile(
        JNIEnv *env, jobject object, jlong handle, jint format, jint width, jint height,
        jint layers, jint fd, jlong offset, jint length) {
    (void)env;
    (void)object;
    ktx_engine_ref *ref;
    ktx_engine *engine = ktx_engine_registry_acquire(handle, &ref);
    bool ok = engine && width > 0 && height > 0 && layers > 0 && fd >= 0 && offset >= 0 && length > 0 &&
              ktx_engine_set_immutable_texture_array_file(engine, (uint32_t)format, (uint32_t)width,
                                                          (uint32_t)height, (uint32_t)layers, fd,
                                                          offset, (size_t)length);
    ktx_engine_ref_release(ref);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlong JNICALL
Java_com_zxhhyj_kap_android_KtxNative_nativeResidentBytes(JNIEnv *env, jobject object, jlong handle) {
    (void)env;
    (void)object;
    ktx_engine_ref *ref;
    ktx_engine *engine = ktx_engine_registry_acquire(handle, &ref);
    uint64_t bytes = engine ? ktx_engine_resident_bytes(engine) : 0;
    ktx_engine_ref_release(ref);
    return bytes > INT64_MAX ? INT64_MAX : (jlong)bytes;
}

JNIEXPORT jboolean JNICALL
Java_com_zxhhyj_kap_android_KtxNative_nativeTrimUploadResources(JNIEnv *env, jobject object, jlong handle) {
    (void)env;
    (void)object;
    ktx_engine_ref *ref;
    ktx_engine *engine = ktx_engine_registry_acquire(handle, &ref);
    bool ok = engine && ktx_engine_trim_upload_resources(engine);
    ktx_engine_ref_release(ref);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlong JNICALL
Java_com_zxhhyj_kap_android_KtxNative_nativeCreate(JNIEnv *env, jobject object) {
    (void)env;
    (void)object;
    return ktx_engine_registry_create();
}

JNIEXPORT void JNICALL
Java_com_zxhhyj_kap_android_KtxNative_nativeDestroy(JNIEnv *env, jobject object, jlong handle) {
    (void)env;
    (void)object;
    ktx_engine_registry_remove(handle);
}

JNIEXPORT jboolean JNICALL
Java_com_zxhhyj_kap_android_KtxNative_nativeSetOutputSurface(
        JNIEnv *env, jobject object, jlong handle, jobject surface, jint width, jint height) {
    (void)object;
    ktx_engine_ref *ref;
    ktx_engine *engine = ktx_engine_registry_acquire(handle, &ref);
    bool ok = false;
    if (engine && surface) {
        ANativeWindow *window = ANativeWindow_fromSurface(env, surface);
        if (window) {
            ok = ktx_engine_set_output_window(engine, window, width, height);
            ANativeWindow_release(window); // The engine retains its own reference.
        } else {
            KTX_JNI_LOGE("ANativeWindow_fromSurface failed");
        }
    }
    ktx_engine_ref_release(ref);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_zxhhyj_kap_android_KtxNative_nativeClearOutputSurface(
        JNIEnv *env, jobject object, jlong handle) {
    (void)env;
    (void)object;
    ktx_engine_registry_retry_deferred();
    ktx_engine_ref *ref;
    ktx_engine *engine = ktx_engine_registry_acquire(handle, &ref);
    if (engine) ktx_engine_clear_output_window(engine);
    ktx_engine_ref_release(ref);
}

JNIEXPORT jboolean JNICALL
Java_com_zxhhyj_kap_android_KtxNative_nativeSetTextureArray(
        JNIEnv *env, jobject object, jlong handle, jbyteArray data) {
    (void)object;
    ktx_engine_ref *ref;
    ktx_engine *engine = ktx_engine_registry_acquire(handle, &ref);
    bool ok = false;
    if (!engine || !data) goto done;
    const jsize length = (*env)->GetArrayLength(env, data);
    if (length <= 0) goto done;
    jbyte *bytes = (*env)->GetByteArrayElements(env, data, NULL);
    if (!bytes) goto done;
    ok = ktx_engine_set_texture_array(engine, (const uint8_t *)bytes, (size_t)length);
    (*env)->ReleaseByteArrayElements(env, data, bytes, JNI_ABORT);

done:
    ktx_engine_ref_release(ref);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_zxhhyj_kap_android_KtxNative_nativeSetTextureArrayRaw(
        JNIEnv *env, jobject object, jlong handle, jint format, jint width, jint height,
        jint layers, jbyteArray data) {
    (void)object;
    ktx_engine_ref *ref;
    ktx_engine *engine = ktx_engine_registry_acquire(handle, &ref);
    bool ok = false;
    if (!engine || !data || width <= 0 || height <= 0 || layers <= 0) goto done;
    const jsize length = (*env)->GetArrayLength(env, data);
    if (length <= 0) goto done;
    jbyte *bytes = (*env)->GetByteArrayElements(env, data, NULL);
    if (!bytes) goto done;
    ok = ktx_engine_set_texture_array_raw(engine, (uint32_t)format, (uint32_t)width,
                                           (uint32_t)height, (uint32_t)layers,
                                           (const uint8_t *)bytes, (size_t)length);
    (*env)->ReleaseByteArrayElements(env, data, bytes, JNI_ABORT);

done:
    ktx_engine_ref_release(ref);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_zxhhyj_kap_android_KtxNative_nativeSetTextureArrayZstd(
        JNIEnv *env, jobject object, jlong handle, jint format, jint width, jint height,
        jint layers, jbyteArray compressed, jint uncompressedLength) {
    (void)object;
    ktx_engine_ref *ref;
    ktx_engine *engine = ktx_engine_registry_acquire(handle, &ref);
    bool ok = false;
    if (!engine || !compressed || width <= 0 || height <= 0 || layers <= 0 ||
        uncompressedLength <= 0) goto done;
    const jsize compressedLength = (*env)->GetArrayLength(env, compressed);
    if (compressedLength <= 0) goto done;
    jbyte *bytes = (*env)->GetByteArrayElements(env, compressed, NULL);
    if (!bytes) goto done;
    ok = ktx_engine_set_texture_array_zstd(engine, (uint32_t)format, (uint32_t)width,
                                            (uint32_t)height, (uint32_t)layers,
                                            (const uint8_t *)bytes, (size_t)compressedLength,
                                            (size_t)uncompressedLength);
    (*env)->ReleaseByteArrayElements(env, compressed, bytes, JNI_ABORT);

done:
    ktx_engine_ref_release(ref);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jbyteArray JNICALL
Java_com_zxhhyj_kap_android_KtxNative_nativeDecompressZstd(
        JNIEnv *env, jobject object, jbyteArray compressed, jint uncompressedLength) {
    (void)object;
    if (!compressed || uncompressedLength <= 0) return NULL;
    const jsize compressedLength = (*env)->GetArrayLength(env, compressed);
    if (compressedLength <= 0) return NULL;
    jbyteArray result = (*env)->NewByteArray(env, uncompressedLength);
    if (!result) return NULL;
    jbyte *raw = (*env)->GetByteArrayElements(env, result, NULL);
    if (!raw) return NULL;
    jbyte *bytes = (*env)->GetByteArrayElements(env, compressed, NULL);
    if (!bytes) {
        (*env)->ReleaseByteArrayElements(env, result, raw, JNI_ABORT);
        return NULL;
    }
    // Decode directly into the Java array without a second native buffer.
    const size_t decoded = ZSTD_decompress(raw, (size_t)uncompressedLength,
                                           (const uint8_t *)bytes, (size_t)compressedLength);
    (*env)->ReleaseByteArrayElements(env, compressed, bytes, JNI_ABORT);
    (*env)->ReleaseByteArrayElements(env, result, raw, 0);
    if (ZSTD_isError(decoded) || decoded != (size_t)uncompressedLength) {
        KTX_JNI_LOGE("ZSTD_decompress failed: %s", ZSTD_getErrorName(decoded));
        return NULL;
    }
    return result;
}

JNIEXPORT jboolean JNICALL
Java_com_zxhhyj_kap_android_KtxNative_nativePresentFrame(
        JNIEnv *env, jobject object, jlong handle, jint layer) {
    (void)env;
    (void)object;
    ktx_engine_ref *ref;
    ktx_engine *engine = ktx_engine_registry_acquire(handle, &ref);
    bool ok = engine && ktx_engine_present_frame(engine, (uint32_t)layer);
    ktx_engine_ref_release(ref);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_zxhhyj_kap_android_KtxNative_nativePresentFrameFile(
        JNIEnv *env, jobject object, jlong handle, jint layer, jint fd, jlong offset, jint length) {
    (void)object;
    ktx_engine_ref *ref;
    ktx_engine *engine = ktx_engine_registry_acquire(handle, &ref);
    bool ok = false;
    int ioError = 0;
    if (engine) {
        if (fd < 0 || offset < 0 || length <= 0 || layer < 0) {
            ioError = EINVAL;
        } else {
            ok = ktx_engine_present_frame_file(engine, (uint32_t)layer, fd, offset,
                                               (size_t)length, &ioError);
        }
        if (ioError != 0) {
            char message[192];
            snprintf(message, sizeof(message), "KTX frame pread failed: %s (errno=%d)",
                     strerror(ioError), ioError);
            jclass errorClass = (*env)->FindClass(env, ioError == EINTR
                    ? "java/io/InterruptedIOException" : "java/io/IOException");
            if (errorClass) {
                (*env)->ThrowNew(env, errorClass, message);
                (*env)->DeleteLocalRef(env, errorClass);
            }
            ok = false;
        }
    }
    ktx_engine_ref_release(ref);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_zxhhyj_kap_android_KtxNative_nativeReady(JNIEnv *env, jobject object, jlong handle) {
    (void)env;
    (void)object;
    ktx_engine_ref *ref;
    ktx_engine *engine = ktx_engine_registry_acquire(handle, &ref);
    bool ok = engine && ktx_engine_ready(engine);
    ktx_engine_ref_release(ref);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_zxhhyj_kap_android_KtxNative_nativePresentFrameBytes(
        JNIEnv *env, jobject object, jlong handle, jint layer, jbyteArray bytes) {
    (void)object;
    ktx_engine_ref *ref;
    ktx_engine *engine = ktx_engine_registry_acquire(handle, &ref);
    bool ok = false;
    if (!engine || !bytes || layer < 0) goto done;
    const size_t length = (size_t)(*env)->GetArrayLength(env, bytes);
    jbyte *data = (*env)->GetByteArrayElements(env, bytes, NULL);
    if (!data) goto done;
    ok = ktx_engine_present_frame_bytes(engine, (uint32_t)layer, data, length);
    (*env)->ReleaseByteArrayElements(env, bytes, data, JNI_ABORT);

done:
    ktx_engine_ref_release(ref);
    return ok ? JNI_TRUE : JNI_FALSE;
}
