// Standalone deterministic tests, build with any C++17 compiler (including Android NDK).
#include "../../main/cpp/drift_corrector.h"
#include "../../main/cpp/output_clock.h"
#include <cassert>
#include <cstdio>
#include <vector>

constexpr int64_t SECOND = 1000000000;
constexpr int64_t MS = 1000000;
constexpr int hz = 48000;

void scheduledBoundary() {
    std::vector<int16_t> pcm(4800, 12000);
    DriftCorrector renderer(pcm.data(), pcm.size(), hz, 1);
    renderer.prepareOutput(hz);
    float block[960];
    renderer.render(block, 480, SECOND, {1, SECOND + 5 * MS, 0, 0});
    for (int i = 0; i < 480; ++i) assert(block[i] == 0);
    for (int i = 240; i < 480; ++i) assert(block[2*i] > 0 && block[2*i] == block[2*i + 1]);
    assert(renderer.cursorNs() == 5 * MS);
    renderer.render(block, 480, SECOND + 10 * MS, {});
    for (float v : block) assert(v == 0);
}

void separateChannels() {
    std::vector<int16_t> pcm(9600);
    for (int i = 0; i < 4800; ++i) { pcm[2*i] = 16384; pcm[2*i+1] = -8192; }
    DriftCorrector renderer(pcm.data(), 4800, hz, 2);
    renderer.prepareOutput(hz);
    float block[960];
    for (int mode = 0; mode <= 2; ++mode) {
        renderer.render(block, 480, SECOND, {mode + 1, SECOND, 0, mode});
        assert(block[500] == (mode == 2 ? -0.25f : 0.5f));
        assert(block[501] == (mode == 1 ? 0.5f : -0.25f));
    }
}

void endAndSeek() {
    const int16_t mono[3]{12000, 23000, 32767};
    DriftCorrector renderer(mono, 3, 24000, 1);
    renderer.prepareOutput(hz);
    float block[32];
    renderer.render(block, 16, SECOND, {1, SECOND, 0, 0});
    for (int i=0; i<12; ++i) assert(block[i] > 0);
    for (int i=12; i<32; ++i) assert(block[i] == 0);
    renderer.render(block, 16, SECOND + MS, {1, SECOND, 0, 0});
    for (float v : block) assert(v == 0);
    renderer.render(block, 16, SECOND, {2, SECOND, 0, 0});
    assert(block[0] > 0);
    renderer.render(block, 16, SECOND + 90 * MS, {3, SECOND, 0, 0});
    for (float v : block) assert(v == 0);
}

void independentRatesAndClocks() {
    const int rate = 44100;
    std::vector<int16_t> pcm(rate * 6, 1234);
    DriftCorrector a(pcm.data(), pcm.size(), rate, 1), b(pcm.data(), pcm.size(), rate, 1);
    a.prepareOutput(hz);
    b.prepareOutput(rate);
    float x[960], y[882];
    const int64_t epoch = 99000 * SECOND;
    for (int n=0; n<500; ++n) {
        a.render(x, 480, SECOND + n * 10 * MS, {42, SECOND + 20 * MS, 0, 0});
        b.render(y, 441, epoch + n * 10 * MS, {42, epoch + 20 * MS, 0, 0});
        assert(std::abs(a.cursorNs() - b.cursorNs()) <= 2);
    }
    assert(std::abs(a.cursorNs() - 4980 * MS) <= 2);
}

void skewAndHiccups() {
    std::vector<int16_t> pcm(6 * hz, 28000);
    DriftCorrector r(pcm.data(), pcm.size(), hz, 1);
    r.prepareOutput(hz);
    float block[960];
    for (int i=0; i<450; ++i) {
        auto timestamp = SECOND + 10 * MS * i + i * 1200LL;
        if (i >= 200) timestamp += 100 * MS;
        r.render(block,480,timestamp,{2,SECOND,0,0});
        assert(std::abs(r.cursorNs() - (timestamp + 10 * MS - SECOND)) < MS);
        for (auto v : block) assert(std::isfinite(v) && v >= 0 && v <= 1);
    }
}

void manualTrimVsClockCorrection() {
    // A one-off local trim must take effect even below the 35 ms drift threshold.
    std::vector<int16_t> pcm(4 * hz, 8000);
    DriftCorrector r(pcm.data(), pcm.size(), hz, 1);
    r.prepareOutput(hz);
    float block[960];
    r.render(block,480,2*SECOND,{1,SECOND,0,0});
    r.render(block,480,2*SECOND+10*MS,{2,SECOND+20*MS,0,0});
    assert(std::abs(r.cursorNs()-SECOND) < 1000);
    // A network offset refresh of 1 ms with the same revision should stay smooth.
    r.render(block,480,2*SECOND+20*MS,{2,SECOND+21*MS,0,0});
    assert(std::abs(r.cursorNs()-(SECOND+10*MS)) < MS/10);
    r.render(block,480,2*SECOND+30*MS,{3,SECOND-MS,0,0});
    assert(std::abs(r.cursorNs()-(SECOND+41*MS)) < 1000);
}

void oneFrameAndTinyCallbacks() {
    static_assert(sizeof(SincSampler) <= 25 * 1024);
    const int16_t pcm[] = {16384, -8192};
    DriftCorrector r(pcm, 1, 8000, 2);
    float block[16];
    std::fill_n(block, 16, 2.0f);
    r.render(block, 0, SECOND, {1, SECOND});
    assert(block[0] == 2);
    r.render(block, 1, SECOND, {1, SECOND});  // No stream rate yet.
    assert(block[0] == 0 && block[1] == 0 && block[2] == 2);
    r.prepareOutput(hz);
    r.render(block, 7, SECOND, {1, SECOND});
    for (int i = 0; i < 6; ++i) {
        assert(block[2*i] > 0 && block[2*i+1] < 0);
        assert(std::abs(block[2*i] + 2 * block[2*i+1]) < 1e-6f);
    }
    assert(block[12] == 0 && block[13] == 0);
    assert(block[14] == 2 && block[15] == 2);

    // Both sides of the longest window lie outside the source.
    SincSampler sampler;
    sampler.prepare(192000, 8000);
    for (double phase : {0.0, 0.1, 0.5, std::nextafter(1.0, 0.0)}) {
        const auto frame = sampler.read(pcm, 1, 2, phase);
        assert(std::abs(frame.left - pcm[0]) < 0.1f);
        assert(std::abs(frame.right - pcm[1]) < 0.1f);
    }
}

void impulsesStayAligned() {
    for (int source : {8000, 44100, hz, 96000, 192000}) {
        const int frames = source / 20;
        std::vector<int16_t> pcm(2 * frames, 0);
        pcm[2 * (source / 50)] = 28000;            // 20 ms left
        pcm[2 * (source * 3 / 100) + 1] = -28000; // 30 ms right
        DriftCorrector r(pcm.data(), frames, source, 2);
        r.prepareOutput(hz);
        float block[2 * (hz / 20)];
        r.render(block, hz / 20, SECOND, {1, SECOND});
        for (int c = 0; c < 2; ++c) {
            int peak = 0;
            for (int i = 1; i < hz / 20; ++i)
                if (std::abs(block[2*i+c]) > std::abs(block[2*peak+c])) peak = i;
            assert(peak == hz * (2+c) / 100);
            assert(std::abs(block[2*peak+c]) > 0.15f);
        }
    }
}

void fullScaleTransitions() {
    // Ringing between two full-scale levels can exceed the input amplitude.
    std::vector<int16_t> pcm(240);
    for (int i = 0; i < 240; ++i) pcm[i] = i % 60 < 30 ? 32767 : -32768;
    DriftCorrector r(pcm.data(), pcm.size(), 8000, 1);
    r.prepareOutput(hz);
    float block[2 * 1440];
    r.render(block, 1440, SECOND, {1, SECOND});
    bool high = false, low = false;
    for (float v : block) {
        assert(std::isfinite(v) && std::abs(v) <= 1);
        high |= v == 1;
        low |= v == -1;
    }
    assert(high && low);
}

// Project 80 ms of steady output onto one frequency. All test tones complete
// an integer number of cycles in this interval. Input amplitude is 0.5.
double responseDb(int source, int tone, int measure) {
    constexpr double tau = 6.283185307179586;
    std::vector<int16_t> pcm(source / 10);
    for (int i = 0; i < source / 10; ++i)
        pcm[i] = static_cast<int16_t>(std::lround(16384 * std::sin(tau * tone * i / source)));
    DriftCorrector r(pcm.data(), pcm.size(), source, 1);
    r.prepareOutput(hz);
    double real = 0, imag = 0;
    float block[960];
    for (int n = 0; n < 9; ++n) {
        r.render(block, 480, SECOND + n * 10 * MS, {1, SECOND});
        if (n == 0) continue;
        for (int i = 0; i < 480; ++i) {
            const double phase = tau * measure * (480*n + i) / hz;
            real += block[2*i] * std::cos(phase);
            imag += block[2*i] * std::sin(phase);
        }
    }
    const double amplitude = 2 * std::hypot(real, imag) / (8 * 480);
    const double db = 20 * std::log10(std::max(1e-12, amplitude / 0.5));
    std::printf("%d -> %d Hz, input %d Hz, measured %d Hz: %.3f dB\n", source, hz, tone, measure, db);
    return db;
}

void resamplingSpectrum() {
    assert(std::abs(responseDb(8000, 3000, 3000)) < 0.05);
    assert(responseDb(8000, 3000, 5000) < -70);
    assert(std::abs(responseDb(44100, 18000, 18000)) < 0.05);
    assert(std::abs(responseDb(96000, 20000, 20000)) < 0.1);
    assert(responseDb(96000, 40000, 8000) < -75);
    assert(responseDb(192000, 28000, 20000) < -75);
}

void outputClockSurvivesStaleStamps() {
    OutputClock clock;
    const auto start = 100 * SECOND;
    const auto origin = start + 140 * MS;
    const auto fallback = 20 * MS;
    assert(clock.presentation(start, 0, fallback) == start + fallback);
    assert(clock.observe(start, 0, origin, origin));
    assert(clock.presentation(start, 0, fallback) == origin);
    // A valid hardware clock wins even if a callback arrives 5 ms late.
    assert(clock.presentation(start + 15 * MS, 10 * MS, fallback) == origin + 10 * MS);
    // Then the driver keeps returning exactly the same timestamp. After a
    // 60 ms stall, keep the calibrated 140 ms delay, not the stale epoch.
    const auto wake = start + 660 * MS;
    assert(!clock.observe(wake, 0, origin, origin));
    assert(!clock.fresh(wake));
    assert(clock.presentation(wake, 600 * MS, fallback) == wake + 140 * MS);
    clock.bufferGrew(10 * MS);
    assert(clock.presentation(wake + 10 * MS, 610 * MS, fallback) == wake + 160 * MS);
    const auto resumed = origin + 70 * MS;
    assert(clock.observe(wake + 20 * MS, 24000, resumed + 500 * MS, resumed));
    assert(clock.presentation(wake + 20 * MS, 620 * MS, fallback) == resumed + 620 * MS);
    // A later timeout must not count the same buffer increase twice.
    assert(clock.presentation(wake + SECOND, 1600 * MS, fallback) == wake + SECOND + 150 * MS);
    // Sample and buffer increase in a single diagnostics poll, before the next callback.
    assert(clock.observe(wake + SECOND, 48000, resumed + SECOND, resumed));
    clock.bufferGrew(10 * MS);
    assert(clock.presentation(wake + SECOND, 1600 * MS, fallback) == wake + SECOND + 150 * MS);
    assert(clock.presentation(wake + 2 * SECOND, 2600 * MS, fallback) == wake + 2 * SECOND + 160 * MS);
}

int main() {
    scheduledBoundary();
    separateChannels();
    endAndSeek();
    independentRatesAndClocks();
    skewAndHiccups();
    manualTrimVsClockCorrection();
    oneFrameAndTinyCallbacks();
    impulsesStayAligned();
    fullScaleTransitions();
    resamplingSpectrum();
    outputClockSurvivesStaleStamps();
    std::puts("PASS: boundary, channels, EOF/seek, two clocks, skew/dropout, manual trim, "
              "tiny buffers, impulses, full scale, spectrum, output clock");
}
