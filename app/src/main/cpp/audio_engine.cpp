#include "audio_engine.h"
#include <chrono>
#include <sys/mman.h>
#include <sys/stat.h>
#include <time.h>

namespace {
int64_t nowNs() {
    timespec stamp{};
    clock_gettime(CLOCK_MONOTONIC, &stamp);
    return stamp.tv_sec * 1000000000LL + stamp.tv_nsec;
}
int64_t nanos(int64_t frames, int rate) {
    return static_cast<int64_t>(static_cast<double>(frames) * 1e9 / rate);
}
}

Playback::Playback(void *address, size_t bytes, int rate, int channels)
    : address_(address), bytes_(bytes),
      renderer_(static_cast<const int16_t *>(address), bytes / (2 * channels), rate, channels) {}

Playback::~Playback() { munmap(address_, bytes_); }

// Single writer. A reader that arrives mid-update uses the previous complete schedule
// for one block. It never waits on the UI or locks an audio callback.
void Playback::schedule(Schedule p) {
    sequence_.fetch_add(1);
    revision_.store(p.revision);
    start_.store(p.startNs);
    position_.store(p.positionNs);
    channel_.store(p.channel);
    sequence_.fetch_add(1);
}

// Oboe recommends reading hardware timestamps outside the real-time callback.
void Playback::sampleClock(oboe::AudioStream &stream) {
    const auto state = stream.getState();
    if (state == oboe::StreamState::Disconnected || state == oboe::StreamState::Closed) {
        failed.store(true);
        return;
    }
    const auto stamp = stream.getTimestamp(CLOCK_MONOTONIC);
    if (!stamp) return;
    const auto point = stamp.value();
    const int hz = stream.getSampleRate();
    const int64_t origin = point.timestamp - nanos(point.position, hz);
    const int64_t latency = origin + nanos(stream.getFramesWritten(), hz) - nowNs();
    if (point.position < 0 || latency < -5000000 || latency > 1500000000) return;
    latencyNs.store(std::max<int64_t>(latency, 0));
    const auto previous = hardwareOrigin_.load();
    hardwareOrigin_.store(previous == 0 || std::abs(origin - previous) > 20000000
        ? origin : previous + (origin - previous) / 5);
}

oboe::DataCallbackResult Playback::onAudioReady(oboe::AudioStream *stream, void *data, int32_t frames) {
    const auto seq = sequence_.load();
    if ((seq & 1u) == 0) {
        Schedule p{revision_.load(), start_.load(), position_.load(), channel_.load()};
        if (sequence_.load() == seq) current_ = p;
    }
    const int rate = stream->getSampleRate();
    const int64_t now = nowNs();
    const int64_t elapsed = nanos(localFrames_, rate);
    const int64_t estimate = now + nanos(std::max(frames, stream->getFramesPerBurst() * 2), rate) - elapsed;
    if (fallbackOrigin_ == 0 || std::abs(estimate - fallbackOrigin_) > 30000000)
        fallbackOrigin_ = estimate;
    else fallbackOrigin_ += (estimate - fallbackOrigin_) / 40;
    const int64_t hw = hardwareOrigin_.load();
    const int64_t at = hw != 0 && hw + elapsed >= now - 10000000 && hw + elapsed < now + 1500000000
        ? hw + elapsed : fallbackOrigin_ + elapsed;
    auto *output = static_cast<float *>(data);
    renderer_.render(output, frames, rate, at, current_);
    localFrames_ += frames;
    positionNs.store(renderer_.cursorNs());
    callbacks.fetch_add(1);
    int64_t signal = 0;
    for (int32_t i = 0; i < frames; ++i)
        if (std::abs(output[2*i]) + std::abs(output[2*i+1]) > 0.00005f) ++signal;
    signalFrames.fetch_add(signal);
    return oboe::DataCallbackResult::Continue;
}

bool AudioEngine::open(int fd, int64_t length, int rate, int channels) {
    struct stat status{};
    if (fd < 0 || length < 2 || length > 384LL * 1024 * 1024 ||
        channels < 1 || channels > 2 || rate < 8000 || rate > 192000 ||
        length % (channels * 2) != 0 || fstat(fd, &status) != 0 ||
        !S_ISREG(status.st_mode) || status.st_size != length) return false;
    auto *address = mmap(nullptr, static_cast<size_t>(length), PROT_READ, MAP_PRIVATE, fd, 0);
    if (address == MAP_FAILED) return false;
    madvise(address, static_cast<size_t>(length), MADV_SEQUENTIAL);
    madvise(address, static_cast<size_t>(std::min<int64_t>(length, 1024 * 1024)), MADV_WILLNEED);
    playback = std::make_shared<Playback>(address, static_cast<size_t>(length), rate, channels);
    oboe::AudioStreamBuilder builder;
    builder.setDirection(oboe::Direction::Output)
        ->setSharingMode(oboe::SharingMode::Shared)
        ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
        ->setUsage(oboe::Usage::Media)
        ->setContentType(oboe::ContentType::Music)
        ->setFormat(oboe::AudioFormat::Float)
        ->setFormatConversionAllowed(true)
        ->setChannelCount(2)
        ->setDataCallback(playback)
        ->setErrorCallback(playback);
    if (builder.openStream(stream) != oboe::Result::OK) {
        builder.setPerformanceMode(oboe::PerformanceMode::None);
        if (builder.openStream(stream) != oboe::Result::OK) return false;
    }
    if (stream->getChannelCount() != 2 || stream->getSampleRate() <= 0 ||
        stream->getFormat() != oboe::AudioFormat::Float) return false;
    stream->setBufferSizeInFrames(stream->getFramesPerBurst() * 3);
    return stream->requestStart() == oboe::Result::OK;
}

// Called only by the IO diagnostics poll, never by the render callback. Some audio
// routes fix their own buffer size. Only grow a tunable buffer after a real underrun.
int32_t AudioEngine::checkBuffer() {
    if (playback->failed.load()) return -1;
    const auto count = stream->getXRunCount();
    if (!count) return -1;
    if (count.value() > xruns_) {
        const auto burst = stream->getFramesPerBurst();
        const auto size = stream->getBufferSizeInFrames();
        const auto limit = std::min(stream->getBufferCapacityInFrames(), burst * 8);
        if (burst > 0 && size > 0 && size < limit) {
            stream->setBufferSizeInFrames(std::min(limit, size + burst));
        }
    }
    xruns_ = count.value();
    return xruns_;
}

AudioEngine::~AudioEngine() {
    if (stream && !playback->failed.load()) {
        stream->requestStop();
        stream->close();
    }
}
