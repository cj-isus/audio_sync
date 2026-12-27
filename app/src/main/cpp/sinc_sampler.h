#pragma once

#include <algorithm>
#include <cmath>
#include <cstdint>

// Random access to the already decoded track lets the kernel stay centred on
// the requested frame. There is no filter delay to add to the pair's clock,
// no history to refill after a seek, and no allocation in an audio callback.
class SincSampler {
public:
    struct Frame { float left, right; };

    // Called after opening the stream and before requestStart(). Reserve a
    // transition band below the output Nyquist limit when downsampling.
    void prepare(int sourceRate, int outputRate) {
        constexpr double pi = 3.14159265358979323846;
        const double ratio = static_cast<double>(sourceRate) / outputRate;
        // A 192 kHz file needs four times the window of a 48 kHz file on the
        // same 48 kHz output. The narrower low-pass response also changes more
        // slowly between samples, so fewer stored fractional phases suffice.
        taps_ = 2 * static_cast<int>(std::ceil(24 * std::clamp(ratio, 1.0, 24.0)));
        phases_ = tableSize / taps_ - 1;
        const double cutoff = ratio <= 1.0 ? 1.0 : 0.94 / ratio;
        fullBand_ = cutoff == 1.0;
        for (int p = 0; p <= phases_; ++p) {
            float *row = weights_ + p * taps_;
            double sum = 0;
            for (int k = 0; k < taps_; ++k) {
                const double x = k - (taps_ / 2 - 1) - static_cast<double>(p) / phases_;
                const double angle = 2 * pi * x / taps_;
                const double blackman = 0.42 + 0.5 * std::cos(angle) + 0.08 * std::cos(2 * angle);
                const double sinc = x == 0 ? cutoff : std::sin(pi * cutoff * x) / (pi * x);
                row[k] = static_cast<float>(sinc * blackman);
                sum += row[k];
            }
            // Preserve DC for every fractional phase, including a one-frame track.
            for (int k = 0; k < taps_; ++k) row[k] = static_cast<float>(row[k] / sum);
        }
    }

    Frame read(const int16_t *pcm, int64_t frames, int channels, double cursor) const {
        const auto pos = static_cast<int64_t>(cursor);
        const double fraction = cursor - pos;
        if (fullBand_ && fraction == 0) {
            const auto *s = pcm + pos * channels;
            return {static_cast<float>(s[0]), static_cast<float>(s[channels - 1])};
        }
        const double phase = fraction * phases_;
        const int row = std::min(static_cast<int>(phase), phases_ - 1);
        const float mix = static_cast<float>(phase - row);
        const auto first = pos - (taps_ / 2 - 1);
        if (first >= 0 && first + taps_ <= frames) {
            return channels == 1 ? filter<1, false>(pcm, frames, first, row, mix)
                                 : filter<2, false>(pcm, frames, first, row, mix);
        }
        return channels == 1 ? filter<1, true>(pcm, frames, first, row, mix)
                             : filter<2, true>(pcm, frames, first, row, mix);
    }

private:
    // Scale to 48 taps per frame at the higher rate, rounded to even length.
    // Adjacent phases are blended. The whole table fits in 25 KiB.
    static constexpr int tableSize = 48 * (128 + 1);
    float weights_[tableSize];
    int taps_ = 0, phases_ = 0;
    bool fullBand_ = false;

    template<int channels, bool edge>
    Frame filter(const int16_t *pcm, int64_t frames, int64_t first, int row, float mix) const {
        const auto *a = weights_ + row * taps_;
        const auto *b = a + taps_;
        float left = 0, right = 0;
        for (int k = 0; k < taps_; ++k) {
            auto index = first + k;
            if constexpr (edge) index = std::clamp<int64_t>(index, 0, frames - 1);
            const auto *s = pcm + index * channels;
            const float weight = a[k] + (b[k] - a[k]) * mix;
            left += s[0] * weight;
            if constexpr (channels == 2) right += s[1] * weight;
        }
        return {left, channels == 1 ? left : right};
    }
};
