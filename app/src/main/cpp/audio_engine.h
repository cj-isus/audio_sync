#pragma once

#include "drift_corrector.h"
#include "output_clock.h"
#include <oboe/Oboe.h>
#include <atomic>
#include <memory>

// A callback is owned by both the stream and the controller. An asynchronous route change
// cannot access a deleted engine or an unmapped track.
class Playback final : public oboe::AudioStreamDataCallback, public oboe::AudioStreamErrorCallback {
public:
    Playback(void *address, size_t bytes, int rate, int channels);
    ~Playback() override;

    oboe::DataCallbackResult onAudioReady(oboe::AudioStream *, void *, int32_t) override;
    void onErrorBeforeClose(oboe::AudioStream *, oboe::Result) override { failed.store(true); }
    void schedule(Schedule plan);
    void prepareOutput(int deviceRate) { renderer_.prepareOutput(deviceRate); }
    void sampleClock(oboe::AudioStream &stream);
    void bufferGrew(int64_t extraNs) { clock_.bufferGrew(extraNs); }
    std::atomic<bool> failed{false};
    std::atomic<int64_t> positionNs{0};
    std::atomic<int64_t> latencyNs{-1};
    std::atomic<int64_t> callbacks{0};
    std::atomic<int64_t> signalFrames{0};
private:
    void *const address_;
    const size_t bytes_;
    DriftCorrector renderer_;
    std::atomic<unsigned> sequence_{0};
    std::atomic<int64_t> revision_{0}, start_{0}, position_{0};
    std::atomic<int32_t> channel_{0};
    OutputClock clock_;
    int64_t localFrames_ = 0;
    Schedule current_;
};

class AudioEngine {
public:
    bool open(int fd, int64_t length, int rate, int channels);
    int32_t checkBuffer();
    ~AudioEngine();
    std::shared_ptr<Playback> playback;
    std::shared_ptr<oboe::AudioStream> stream;
private:
    int32_t xruns_ = 0;
};
