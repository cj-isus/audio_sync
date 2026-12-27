#include "audio_engine.h"
#include <jni.h>
#include <new>

extern "C" {

JNIEXPORT jlong JNICALL Java_ru_audiosynchronizer_audio_AudioEngine_nativeOpen(
        JNIEnv *, jobject, jint fd, jlong bytes, jint rate, jint channels) {
    try {
        auto engine = std::make_unique<AudioEngine>();
        if (engine->open(fd, bytes, rate, channels)) return reinterpret_cast<jlong>(engine.release());
    } catch (const std::exception &) {
        // Never allow native exceptions to unwind through a JNI frame.
    }
    return 0;
}

JNIEXPORT void JNICALL Java_ru_audiosynchronizer_audio_AudioEngine_nativeSchedule(
        JNIEnv *, jobject, jlong ptr, jlong revision, jlong startNs, jlong positionNs, jint channel) {
    if (!ptr || channel < 0 || channel > 2 || positionNs < 0) return;
    auto *engine = reinterpret_cast<AudioEngine *>(ptr);
    engine->playback->schedule({revision, startNs, positionNs, channel});
}

JNIEXPORT void JNICALL Java_ru_audiosynchronizer_audio_AudioEngine_nativeStats(
        JNIEnv *env, jobject, jlong ptr, jlongArray output) {
    if (!ptr || !output || env->GetArrayLength(output) != 6) return;
    auto *engine = reinterpret_cast<AudioEngine *>(ptr);
    auto &audio = *engine->playback;
    auto &stream = *engine->stream;
    if (!audio.failed.load()) audio.sampleClock(stream);
    const int32_t xruns = engine->checkBuffer();
    const jlong values[6] = {audio.positionNs.load(), audio.latencyNs.load(),
        audio.callbacks.load(), audio.signalFrames.load(), xruns, audio.failed.load() ? 1 : 0};
    env->SetLongArrayRegion(output, 0, 6, values);
}

JNIEXPORT void JNICALL Java_ru_audiosynchronizer_audio_AudioEngine_nativeClose(
        JNIEnv *, jobject, jlong ptr) {
    delete reinterpret_cast<AudioEngine *>(ptr);
}
}
