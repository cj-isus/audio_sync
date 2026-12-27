// Standalone deterministic tests, build with any C++17 compiler (including Android NDK).
#include "../../main/cpp/drift_corrector.h"
#include <cassert>
#include <cstdio>
#include <vector>

constexpr int64_t SECOND = 1000000000;
constexpr int64_t MS = 1000000;
constexpr int hz = 48000;

void scheduledBoundary() {
    std::vector<int16_t> pcm(4800, 12000);
    DriftCorrector renderer(pcm.data(), pcm.size(), hz, 1);
    float block[960];
    renderer.render(block, 480, hz, SECOND, {1, SECOND + 5 * MS, 0, 0});
    for (int i = 0; i < 480; ++i) assert(block[i] == 0);
    for (int i = 240; i < 480; ++i) assert(block[2*i] > 0 && block[2*i] == block[2*i + 1]);
    assert(renderer.cursorNs() == 5 * MS);
    renderer.render(block, 480, hz, SECOND + 10 * MS, {});
    for (float v : block) assert(v == 0);
}

void separateChannels() {
    std::vector<int16_t> pcm(9600);
    for (int i = 0; i < 4800; ++i) { pcm[2*i] = 16384; pcm[2*i+1] = -8192; }
    DriftCorrector renderer(pcm.data(), 4800, hz, 2);
    float block[960];
    for (int mode = 0; mode <= 2; ++mode) {
        renderer.render(block, 480, hz, SECOND, {mode + 1, SECOND, 0, mode});
        assert(block[500] == (mode == 2 ? -0.25f : 0.5f));
        assert(block[501] == (mode == 1 ? 0.5f : -0.25f));
    }
}

void endAndSeek() {
    const int16_t mono[3]{12000, 23000, 32767};
    DriftCorrector renderer(mono, 3, 24000, 1);
    float block[32];
    renderer.render(block, 16, hz, SECOND, {1, SECOND, 0, 0});
    for (int i=0; i<12; ++i) assert(block[i] > 0);
    for (int i=12; i<32; ++i) assert(block[i] == 0);
    renderer.render(block, 16, hz, SECOND + MS, {1, SECOND, 0, 0});
    for (float v : block) assert(v == 0);
    renderer.render(block, 16, hz, SECOND, {2, SECOND, 0, 0});
    assert(block[0] > 0);
    renderer.render(block, 16, hz, SECOND + 90 * MS, {3, SECOND, 0, 0});
    for (float v : block) assert(v == 0);
}

void independentRatesAndClocks() {
    const int rate = 44100;
    std::vector<int16_t> pcm(rate * 6, 1234);
    DriftCorrector a(pcm.data(), pcm.size(), rate, 1), b(pcm.data(), pcm.size(), rate, 1);
    float x[960], y[882];
    const int64_t epoch = 99000 * SECOND;
    for (int n=0; n<500; ++n) {
        a.render(x, 480, 48000, SECOND + n * 10 * MS, {42, SECOND + 20 * MS, 0, 0});
        b.render(y, 441, 44100, epoch + n * 10 * MS, {42, epoch + 20 * MS, 0, 0});
        assert(std::abs(a.cursorNs() - b.cursorNs()) <= 2);
    }
    assert(std::abs(a.cursorNs() - 4980 * MS) <= 2);
}

void skewAndHiccups() {
    std::vector<int16_t> pcm(6 * hz, 28000);
    DriftCorrector r(pcm.data(), pcm.size(), hz, 1);
    float block[960];
    for (int i=0; i<450; ++i) {
        auto timestamp = SECOND + 10 * MS * i + i * 1200LL;
        if (i >= 200) timestamp += 100 * MS;
        r.render(block,480,hz,timestamp,{2,SECOND,0,0});
        assert(std::abs(r.cursorNs() - (timestamp + 10 * MS - SECOND)) < MS);
        for (auto v : block) assert(std::isfinite(v) && v >= 0 && v <= 1);
    }
}

int main() {
    scheduledBoundary();
    separateChannels();
    endAndSeek();
    independentRatesAndClocks();
    skewAndHiccups();
    std::puts("PASS: boundary, channels, EOF/seek, two clocks, skew/dropout");
}
