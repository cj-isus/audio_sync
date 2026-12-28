"use strict";

const assert = require("node:assert/strict");
const { createHash } = require("node:crypto");
const { test } = require("node:test");
const { generate, read, estimate } = require("../docs/calibration/measure.js");
const suggestedTrims = require("../docs/calibration/calibration.js");

// Use a separate mono recorder model, independent of the stereo WAV generator.
// One delay per second. A null value leaves just the recording noise.
function recording(delays, rate = 16000, rightLevel = -2400) {
  const size = delays.length * rate * 2;
  const wav = Buffer.alloc(44 + size);
  wav.write("RIFF", 0);
  wav.writeUInt32LE(wav.length - 8, 4);
  wav.write("WAVEfmt ", 8);
  wav.writeUInt32LE(16, 16);
  wav.writeUInt16LE(1, 20);
  wav.writeUInt16LE(1, 22);
  wav.writeUInt32LE(rate, 24);
  wav.writeUInt32LE(rate * 2, 28);
  wav.writeUInt16LE(2, 32);
  wav.writeUInt16LE(16, 34);
  wav.write("data", 36);
  wav.writeUInt32LE(size, 40);

  let seed = 41;
  for (let pos = 44; pos < wav.length; pos += 2) {
    seed = (seed * 16807) % 2147483647;
    wav.writeInt16LE(seed % 301 - 150, pos);
  }
  function tone(time, hz, gain) {
    const start = Math.round(time * rate);
    for (let n = 0; n < rate * 0.024; n++) {
      const pos = 44 + 2 * (start + n);
      const value = Math.round(gain * Math.sin(2 * Math.PI * hz * n / rate));
      wav.writeInt16LE(wav.readInt16LE(pos) + value, pos);
    }
  }
  delays.forEach((delay, second) => {
    if (delay === null) return;
    tone(second + 0.5, 1500, 4200);
    tone(second + 0.5 + delay / 1000, 2500, rightLevel);
  });
  return wav.buffer;
}

function withJunk(buffer) {
  // An odd length chunk needs a padding byte outside its declared payload.
  const input = Buffer.from(buffer);
  const wav = Buffer.alloc(input.length + 14);
  input.copy(wav, 0, 0, 12);
  wav.writeUInt32LE(wav.length - 8, 4);
  wav.write("JUNK", 12);
  wav.writeUInt32LE(5, 16);
  wav.set([234, 41, 0, 117, 207], 20);
  input.copy(wav, 26, 12);
  return wav.buffer;
}

function analyze(wav) {
  const { samples, rate, original } = read(wav);
  assert.equal(original, false);
  return estimate(samples, rate);
}

test("reference WAV matches measure_delay.py and stays marked as original with metadata", () => {
  const wav = generate();
  const hash = createHash("sha256").update(new Uint8Array(wav)).digest("hex");
  assert.equal(hash, "0cbd29b0743353a84ef6cde457d1f3a704a302e976cdbe055600fa6daa456808");
  assert.equal(read(wav).original, true);
  assert.equal(read(withJunk(wav)).original, true);
});

test("the two stereo examples reverse the delay and keep all 16 pairs", () => {
  for (const delay of [-23, 23]) {
    const result = analyze(generate(delay));
    assert.equal(result.right_minus_left_ms, delay);
    assert.equal(result.pulses, 16);
  }
});

for (const [delay, first, second] of [
  [-350, -175, 175], [-23, 0, 23], [23, 23, 0], [350, 175, -175]
]) {
  test("recording and slider settings for right minus left = " + delay + " ms", () => {
    const result = analyze(withJunk(recording(Array(8).fill(delay))));
    assert.equal(result.pulses, 8);
    assert.equal(result.right_minus_left_ms, delay);
    assert.equal(result.median_deviation_ms, 0);
    assert.equal(result.pairs.length, 8);
    for (const pair of result.pairs) assert.equal(pair.right - pair.left, delay);
    assert.deepEqual(suggestedTrims(result, 0, 0), { kind: "adjust", first, second });
  });
}

test("six valid pairs at 44.1 kHz suffice despite a dropped pulse", () => {
  const result = analyze(recording([23, 23, 23, null, 23, 23, 23], 44100));
  assert.equal(result.pulses, 6);
  assert.ok(Math.abs(result.right_minus_left_ms - 23) <= 1);
});

test("a louder marker does not move the leading edge of a quieter marker", () => {
  for (const delay of [4, 26]) {
    const result = analyze(recording(Array(8).fill(delay), 16000, -840));
    assert.ok(Math.abs(result.right_minus_left_ms - delay) <= 1);
    assert.equal(result.pulses, 8);
  }
});

test("do not pair adjacent seconds if the lag is outside the measurement range", () => {
  for (const delay of [-710, 710]) {
    // Let the entire leading and trailing marker fit within the recording.
    const wav = recording([null, ...Array(8).fill(delay), null]);
    assert.throws(() => analyze(wav), /Начало и конец/);
  }
});

test("a regular first half must not mask unstable markers on one side", () => {
  const wav = recording([18, 18, 18, 18, 18, 18, 18, 52, 92, 55, 80, 40, 74, 45, 91, 55]);
  assert.throws(() => analyze(wav), /нестабильна/);
});

test("a short onset followed by a strong reflection in the same band is ambiguous", () => {
  const wav = recording(Array(8).fill(44));
  const pcm = new Int16Array(wav, 44);
  for (let second = 0; second < 8; second++) {
    const time = second * 16000 + 8000;
    pcm.copyWithin(time - 352, time, time + 128);
  }
  assert.throws(() => analyze(wav), /пар импульсов/);
});

test("reject non-PCM, truncated and out-of-duration WAV files", () => {
  const wav = recording(Array(6).fill(null));
  assert.throws(() => read(wav.slice(0, -1)), /повреждён/);
  new DataView(wav).setUint16(20, 3, true);
  assert.throws(() => read(wav), /PCM WAV/);
  for (const seconds of [5, 61]) {
    assert.throws(() => read(recording(Array(seconds).fill(null))), /6 до 60/);
  }
});

test("reject noise alone, too few pairs, excessive delay and unstable timing", () => {
  assert.throws(() => analyze(recording(Array(8).fill(null))), /маркера/);
  assert.throws(() => analyze(recording([23, 23, 23, null, 23, 23])), /шесть пар/);
  assert.throws(() => analyze(recording(Array(8).fill(351))), /шесть пар/);
  assert.throws(() => analyze(recording([15, 15, 15, 15, 80, 80, 80, 80])), /нестабильна/);
});

test("round a half-millisecond tie to the nearest even setting", () => {
  const result = analyze(recording([4, 5, 4, 5, 4, 5], 32000));
  assert.equal(result.right_minus_left_ms, 4.5);
  assert.deepEqual(suggestedTrims(result, 10, 0), { kind: "adjust", first: 14, second: 0 });
});

test("half-millisecond ties at either slider limit still allow correction", () => {
  for (const sign of [-1, 1]) {
    const result = analyze(recording([3, 4, 3, 4, 3, 4].map(v => sign * v)));
    assert.equal(result.right_minus_left_ms, sign * 3.5);
    const first = sign > 0 ? 250 : -247;
    const second = sign > 0 ? -247 : 250;
    assert.deepEqual(suggestedTrims(result, first, second), {
      kind: "adjust", first: sign * 250, second: -sign * 250
    });
    assert.deepEqual(suggestedTrims(result, sign * 250, -sign * 250), { kind: "limit" });
  }
});

test("small differences keep prior settings and invalid slider positions are rejected", () => {
  const result = analyze(recording([0, 0, 0, 0, 0, 0]));
  assert.deepEqual(suggestedTrims(result, 12, -9), { kind: "small", first: 12, second: -9 });
  const jitter = analyze(recording([1, 5, 1, 5, 1, 5]));
  assert.equal(jitter.right_minus_left_ms, 3);
  assert.equal(jitter.median_deviation_ms, 2);
  assert.deepEqual(suggestedTrims(jitter, 0, 0), { kind: "small", first: 0, second: 0 });
  for (const value of [-251, 251, 0.5, NaN, "2"]) {
    assert.throws(() => suggestedTrims(result, value, 0), /целых/);
    assert.throws(() => suggestedTrims(result, 0, value), /целых/);
  }
});
