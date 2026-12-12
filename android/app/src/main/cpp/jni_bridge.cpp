// JNI bridge for com.sonarpresence.recorder.NativeEngine (a Kotlin object).
#include <jni.h>

#include <string>

#include "SonarEngine.h"

namespace {
SonarEngine gEngine;

std::string toString(JNIEnv *env, jstring s) {
    if (!s) return {};
    const char *c = env->GetStringUTFChars(s, nullptr);
    std::string out(c ? c : "");
    if (c) env->ReleaseStringUTFChars(s, c);
    return out;
}
}  // namespace

extern "C" {

JNIEXPORT jint JNICALL
Java_com_sonarpresence_recorder_NativeEngine_nativeOpen(JNIEnv *, jobject, jint rate, jint preset) {
    return gEngine.open(rate, preset);
}

JNIEXPORT jint JNICALL
Java_com_sonarpresence_recorder_NativeEngine_nativeStart(JNIEnv *env, jobject, jfloatArray tx,
                                                         jboolean loop, jfloat amplitude,
                                                         jint fadeFrames, jstring rxPath,
                                                         jstring timingPath) {
    const jsize n = env->GetArrayLength(tx);
    jfloat *data = env->GetFloatArrayElements(tx, nullptr);
    jint r = gEngine.start(data, n, loop == JNI_TRUE, amplitude, fadeFrames,
                           toString(env, rxPath), toString(env, timingPath));
    env->ReleaseFloatArrayElements(tx, data, JNI_ABORT);
    return r;
}

JNIEXPORT void JNICALL
Java_com_sonarpresence_recorder_NativeEngine_nativeStop(JNIEnv *, jobject) { gEngine.stop(); }

JNIEXPORT void JNICALL
Java_com_sonarpresence_recorder_NativeEngine_nativeClose(JNIEnv *, jobject) { gEngine.close(); }

JNIEXPORT jint JNICALL
Java_com_sonarpresence_recorder_NativeEngine_nativeReadTap(JNIEnv *env, jobject, jfloatArray dst) {
    const jsize n = env->GetArrayLength(dst);
    jfloat *data = env->GetFloatArrayElements(dst, nullptr);
    jint got = gEngine.readTap(data, n);
    env->ReleaseFloatArrayElements(dst, data, 0);
    return got;
}

JNIEXPORT jlongArray JNICALL
Java_com_sonarpresence_recorder_NativeEngine_nativeStats(JNIEnv *env, jobject) {
    int64_t s[SonarEngine::kStatCount];
    gEngine.stats(s, SonarEngine::kStatCount);
    jlongArray out = env->NewLongArray(SonarEngine::kStatCount);
    jlong tmp[SonarEngine::kStatCount];
    for (int i = 0; i < SonarEngine::kStatCount; ++i) tmp[i] = static_cast<jlong>(s[i]);
    env->SetLongArrayRegion(out, 0, SonarEngine::kStatCount, tmp);
    return out;
}

JNIEXPORT jstring JNICALL
Java_com_sonarpresence_recorder_NativeEngine_nativeInfo(JNIEnv *env, jobject) {
    return env->NewStringUTF(gEngine.info().c_str());
}

}  // extern "C"
