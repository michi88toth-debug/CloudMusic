#include <jni.h>
#include <chromaprint.h>
#include <string>
#include <vector>

extern "C" JNIEXPORT jstring JNICALL
Java_ch_cloudmusic_app_ChromaprintBridge_nativeFingerprint(
        JNIEnv *env, jobject /* thiz */, jshortArray pcm, jint sampleRate, jint channels) {
    if (pcm == nullptr || sampleRate <= 0 || channels <= 0) return nullptr;
    const jsize count = env->GetArrayLength(pcm);
    if (count <= 0) return nullptr;
    jboolean copied = JNI_FALSE;
    jshort *samples = env->GetShortArrayElements(pcm, &copied);
    if (samples == nullptr) return nullptr;
    ChromaprintContext *ctx = chromaprint_new(CHROMAPRINT_ALGORITHM_DEFAULT);
    if (ctx == nullptr) {
        env->ReleaseShortArrayElements(pcm, samples, JNI_ABORT);
        return nullptr;
    }
    std::string result;
    if (chromaprint_start(ctx, sampleRate, channels) &&
        chromaprint_feed(ctx, reinterpret_cast<const int16_t *>(samples), count) &&
        chromaprint_finish(ctx)) {
        char *fingerprint = nullptr;
        if (chromaprint_get_fingerprint(ctx, &fingerprint) && fingerprint != nullptr) {
            result.assign(fingerprint);
            chromaprint_dealloc(fingerprint);
        }
    }
    chromaprint_free(ctx);
    env->ReleaseShortArrayElements(pcm, samples, JNI_ABORT);
    if (result.empty()) return nullptr;
    return env->NewStringUTF(result.c_str());
}
