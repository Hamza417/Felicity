#include <jni.h>
#include "NativeResampler.h"

extern "C"
JNIEXPORT jlong JNICALL
Java_app_simple_felicity_engine_audio_NativeResampler_nativeCreate(JNIEnv *env, jobject thiz,
                                                                   jint srcRate, jint dstRate,
                                                                   jint channels, jint quality) {
    auto *resampler = new NativeResampler(srcRate, dstRate, channels, quality);
    return reinterpret_cast<jlong>(resampler);
}

extern "C"
JNIEXPORT jint JNICALL
Java_app_simple_felicity_engine_audio_NativeResampler_nativeProcess(JNIEnv *env, jobject thiz,
                                                                    jlong handle,
                                                                    jfloatArray input,
                                                                    jint inFrames,
                                                                    jfloatArray output,
                                                                    jint outOffsetFloats,
                                                                    jint maxOutFrames,
                                                                    jfloat gain) {
    if (handle == 0) return 0;
    auto *resampler = reinterpret_cast<NativeResampler *>(handle);

    jfloat *inPtr = env->GetFloatArrayElements(input, nullptr);
    jfloat *outPtr = env->GetFloatArrayElements(output, nullptr);

    int framesWritten = resampler->process(inPtr, inFrames, outPtr + outOffsetFloats, maxOutFrames,
                                           gain);

    env->ReleaseFloatArrayElements(input, inPtr, JNI_ABORT); // No changes to input
    env->ReleaseFloatArrayElements(output, outPtr, 0); // Copy back output

    return framesWritten;
}

extern "C"
JNIEXPORT void JNICALL
Java_app_simple_felicity_engine_audio_NativeResampler_nativeReset(JNIEnv *env, jobject thiz,
                                                                  jlong handle) {
    if (handle != 0) {
        reinterpret_cast<NativeResampler *>(handle)->reset();
    }
}

extern "C"
JNIEXPORT void JNICALL
Java_app_simple_felicity_engine_audio_NativeResampler_nativeDestroy(JNIEnv *env, jobject thiz,
                                                                    jlong handle) {
    if (handle != 0) {
        delete reinterpret_cast<NativeResampler *>(handle);
    }
}
