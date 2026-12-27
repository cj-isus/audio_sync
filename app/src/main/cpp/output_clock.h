#pragma once

#include <algorithm>
#include <atomic>
#include <cstdint>
#include <cstdlib>

// Each stream has one polling thread and one audio callback. All times are in
// CLOCK_BOOTTIME nanoseconds. The callback never queries or waits for the driver.
class OutputClock {
public:
    // Called by the stats poll. A repeated position is not a new measurement.
    bool observe(int64_t now, int64_t frame, int64_t timestamp, int64_t origin) {
        if (frame <= lastFrame_ || timestamp <= lastTimestamp_) return false;
        lastFrame_ = frame;
        lastTimestamp_ = timestamp;
        const auto previous = origin_.load();
        if (fresh(now) && std::abs(origin - previous) <= 20000000)
            origin = previous + (origin - previous) / 5;
        // The same poll may grow the buffer immediately after sampling.
        // Only subtract the growth already covered by this measurement.
        observedGrowth_.store(growthNs_.load());
        origin_.store(origin);
        observedAt_.store(now);
        return true;
    }

    bool fresh(int64_t now) const {
        const auto at = observedAt_.load();
        return at != 0 && now - at <= maxAgeNs;
    }

    void bufferGrew(int64_t extraNs) {
        if (extraNs > 0) growthNs_.fetch_add(extraNs);
    }

    // Callback only. Estimate the time of frame zero from callback cadence.
    // A valid hardware sample teaches us this route's additional output delay.
    int64_t presentation(int64_t now, int64_t elapsed, int64_t defaultDelay) {
        const auto estimate = now - elapsed;
        if (!callbackOrigin_ || std::abs(estimate - callbackOrigin_) > 30000000)
            callbackOrigin_ = estimate;
        else callbackOrigin_ += (estimate - callbackOrigin_) / 40;
        const auto at = observedAt_.load();
        const auto origin = origin_.load();
        const auto growth = growthNs_.load();
        const auto predicted = origin + elapsed;
        if (at != 0 && now - at <= maxAgeNs &&
            predicted >= now - 10000000 && predicted < now + maxDelayNs) {
            // Calibrate once per NEW sample. Reusing the same stamp after a
            // callback stall must not erase the last good delay estimate.
            if (at != calibratedAt_) {
                calibratedAt_ = at;
                routeDelay_ = origin - callbackOrigin_ - observedGrowth_.load();
            }
            return predicted;
        }
        const auto delay = (calibratedAt_ ? routeDelay_ : defaultDelay) + growth;
        return callbackOrigin_ + elapsed + std::clamp<int64_t>(delay, 0, maxDelayNs);
    }

private:
    static constexpr int64_t maxAgeNs = 500000000;
    static constexpr int64_t maxDelayNs = 1500000000;
    std::atomic<int64_t> observedAt_{0}, origin_{0}, growthNs_{0}, observedGrowth_{0};
    int64_t lastFrame_ = -1, lastTimestamp_ = -1; // poll only
    int64_t callbackOrigin_ = 0, calibratedAt_ = 0, routeDelay_ = 0; // callback only
};
