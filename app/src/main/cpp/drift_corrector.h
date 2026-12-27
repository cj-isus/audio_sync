#pragma once

#include "sinc_sampler.h"
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>

// Source positions are always in the original sample rate. The output hardware may run
// at a different speed. Keep fractional phase between callbacks, including mono input.
struct Schedule {
    int64_t revision = 0;
    int64_t startNs = 0;      // Local CLOCK_BOOTTIME, including the user trim.
    int64_t positionNs = 0;
    int32_t channel = 0;     // 0 stereo, 1 left, 2 right
};

class DriftCorrector {
public:
    DriftCorrector(const int16_t *samples, int64_t frames, int rate, int channels)
        : samples_(samples), frames_(frames), rate_(rate), channels_(channels) {}

    void prepareOutput(int deviceRate) {
        deviceRate_ = deviceRate;
        revision_ = 0;
        if (deviceRate > 0) sampler_.prepare(rate_, deviceRate);
    }

    void render(float *output, int count, int64_t firstPresentationNs, Schedule plan) {
        if (count <= 0) return;
        std::memset(output, 0, static_cast<size_t>(count) * 2 * sizeof(float));
        const int deviceRate = deviceRate_;
        if (plan.revision <= 0 || deviceRate <= 0) {
            revision_ = 0;
            return;
        }
        const double elapsed = static_cast<double>(firstPresentationNs - plan.startNs);
        const double first = std::ceil(-elapsed * deviceRate / 1e9);
        if (first >= count) {
            revision_ = 0;
            return;
        }
        const int skip = static_cast<int>(std::max(0.0, first));
        const double ratio = static_cast<double>(rate_) / deviceRate;
        const double target = (plan.positionNs + elapsed) * rate_ / 1e9 + skip * ratio;
        const double delta = target - cursor_;
        const bool realign = revision_ != plan.revision || std::abs(delta) > rate_ * 0.035;
        if (realign) {
            cursor_ = std::max(0.0, target);
            fade_ = 0;
            revision_ = plan.revision;
        }
        // A 0.4% cap prevents network jitter from causing a pitch jump. Large discontinuities
        // (seek, long underrun) get a new position and a short fade instead of stale audio.
        const double correction = realign ? 0.0 : std::clamp(delta / (rate_ * 0.40), -0.004, 0.004);
        const double step = ratio * (1.0 + correction);
        const double blockCursor = cursor_;
        const int fadeFrames = std::max(1, deviceRate / 250);
        for (int i = skip; i < count && cursor_ < frames_; ++i) {
            const auto sample = sampler_.read(samples_, frames_, channels_, cursor_);
            if (fade_ < fadeFrames) ++fade_;
            const float gain = std::min(static_cast<float>(fade_) / fadeFrames,
                static_cast<float>((frames_ - cursor_) / (step * fadeFrames))) / 32768.0f;
            // Band-limited interpolation can overshoot between full-scale samples.
            const float left = std::clamp(sample.left * gain, -1.0f, 1.0f);
            const float right = std::clamp(sample.right * gain, -1.0f, 1.0f);
            output[i * 2] = plan.channel == 2 ? right : left;
            output[i * 2 + 1] = plan.channel == 1 ? left : right;
            // Avoid accumulating a fractional rounding error for every sample.
            cursor_ = blockCursor + (i - skip + 1) * step;
        }
    }

    int64_t cursorNs() const { return static_cast<int64_t>(cursor_ * 1e9 / rate_); }

private:
    const int16_t *samples_;
    const int64_t frames_;
    const int rate_;
    const int channels_;
    SincSampler sampler_;
    int deviceRate_ = 0;
    double cursor_ = 0;
    int64_t revision_ = 0;
    int fade_ = 0;
};
