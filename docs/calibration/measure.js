// Browser counterpart of tools/measure_delay.py. Times and offsets are in milliseconds.
const PairMeasure = (() => {
  "use strict";

  const RATE = 48000;
  const SECONDS = 16;
  const FREQUENCIES = [1500, 2500];
  const MIN_PAIRS = 6;
  const TONE_WINDOW = 16;
  const MAX_DELAY = 350;
  const RATES = [16000, 32000, 44100, RATE];
  const FORMAT = "Нужен PCM WAV 16 бит, моно или стерео, 16, 32, 44,1 или 48 кГц.";
  const INCOMPLETE = "Файл повреждён или прочитан не полностью. Сохраните запись заново.";
  const SOURCE_SIZE = 44 + SECONDS * RATE * 4;

  // Python rounds ties to even. This matters at half-sample positions at 44.1 kHz.
  function roundEven(v) {
    const n = Math.floor(v);
    return v - n === 0.5 ? n + (n & 1) : Math.round(v);
  }

  function generate(delayMs = 0) {
    if (!Number.isFinite(delayMs) || Math.abs(delayMs) > MAX_DELAY) {
      throw new Error("Выберите разницу от −350 до +350 мс.");
    }
    const buffer = new ArrayBuffer(SOURCE_SIZE);
    const view = new DataView(buffer);
    function tag(at, name) {
      for (let i = 0; i < 4; i++) view.setUint8(at + i, name.charCodeAt(i));
    }
    tag(0, "RIFF");
    view.setUint32(4, SOURCE_SIZE - 8, true);
    tag(8, "WAVE");
    tag(12, "fmt ");
    view.setUint32(16, 16, true);
    view.setUint16(20, 1, true);
    view.setUint16(22, 2, true);
    view.setUint32(24, RATE, true);
    view.setUint32(28, RATE * 4, true);
    view.setUint16(32, 4, true);
    view.setUint16(34, 16, true);
    tag(36, "data");
    view.setUint32(40, SOURCE_SIZE - 44, true);

    const length = RATE * 0.024;
    const edge = RATE * 0.002;
    FREQUENCIES.forEach((hz, channel) => {
      const shift = Math.max(0, channel === 0 ? -delayMs : delayMs);
      const start = RATE / 2 + roundEven(shift * RATE / 1000);
      for (let i = 0; i < length; i++) {
        const envelope = Math.min(1, i / edge, (length - i - 1) / edge);
        const value = roundEven(4100 * envelope * Math.sin(2 * Math.PI * i * hz / RATE));
        for (let second = 0; second < SECONDS; second++) {
          const frame = second * RATE + start + i;
          view.setInt16(44 + 4 * frame + 2 * channel, value, true);
        }
      }
    });
    return buffer;
  }

  function checkLength(frames, rate) {
    if (!RATES.includes(rate)) throw new Error(FORMAT);
    if (frames < 6 * rate || frames > 60 * rate) {
      throw new Error("Запишите от 6 до 60 секунд с проверочными импульсами.");
    }
  }

  function read(buffer) {
    let view;
    try { view = new DataView(buffer); }
    catch { throw new Error(FORMAT); }
    const u16 = at => view.getUint16(at, true);
    const u32 = at => view.getUint32(at, true);
    function tag(at) {
      return String.fromCharCode(view.getUint8(at), view.getUint8(at + 1),
        view.getUint8(at + 2), view.getUint8(at + 3));
    }
    if (view.byteLength < 12 || tag(0) !== "RIFF" || tag(8) !== "WAVE") throw new Error(FORMAT);
    const end = 8 + u32(4);
    if (end < 12 || end > view.byteLength) throw new Error(INCOMPLETE);

    let channels, rate, dataPos, frames;
    for (let at = 12; at < end;) {
      if (end - at < 8) throw new Error(INCOMPLETE);
      const name = tag(at);
      const size = u32(at + 4);
      const pos = at + 8;
      at = pos + size + (size & 1); // RIFF chunks are word-aligned, even metadata.
      if (at > end) throw new Error(INCOMPLETE);
      if (name === "fmt ") {
        if (rate !== undefined || size < 16) throw new Error(INCOMPLETE);
        channels = u16(pos + 2);
        rate = u32(pos + 4);
        if (u16(pos) !== 1 || (channels !== 1 && channels !== 2) ||
            u16(pos + 14) !== 16 || u16(pos + 12) !== channels * 2 ||
            u32(pos + 8) !== rate * channels * 2) throw new Error(FORMAT);
      } else if (name === "data") {
        if (dataPos !== undefined || !channels || size % (channels * 2)) throw new Error(INCOMPLETE);
        dataPos = pos;
        frames = size / (channels * 2);
      }
    }
    if (dataPos === undefined) throw new Error(INCOMPLETE);
    checkLength(frames, rate);

    const samples = new Int16Array(frames);
    for (let i = 0, pos = dataPos; i < frames; i++, pos += channels * 2) {
      const left = view.getInt16(pos, true);
      samples[i] = channels === 1 ? left : Math.floor((left + view.getInt16(pos + 2, true)) / 2);
    }
    let original = false;
    // Compare the PCM itself. Some file managers add metadata to a WAV.
    if (frames === RATE * SECONDS && channels === 2 && rate === RATE) {
      const reference = new Uint8Array(generate(), 44);
      const bytes = new Uint8Array(buffer, dataPos, frames * 4);
      original = bytes.every((v, i) => v === reference[i]);
    }
    return { samples, rate, channels, original };
  }

  function middle(sorted) {
    const m = Math.floor(sorted.length / 2);
    return sorted.length % 2 ? sorted[m] : (sorted[m - 1] + sorted[m]) / 2;
  }

  function markers(samples, rate, hz) {
    // Measure both quadratures so the recorder's phase and polarity do not matter.
    function detector(windowMs) {
      const n = roundEven(rate * windowMs / 1000);
      const c = new Float64Array(n);
      const s = new Float64Array(n);
      for (let i = 0; i < n; i++) {
        const phase = 2 * Math.PI * i * hz / rate;
        c[i] = Math.cos(phase);
        s[i] = Math.sin(phase);
      }
      return ms => {
        const start = roundEven(ms * rate / 1000);
        if (start + n > samples.length) return 0;
        let x = 0, y = 0;
        for (let i = 0; i < n; i++) {
          const v = samples[start + i];
          x += v * c[i];
          y += v * s[i];
        }
        return Math.hypot(x, y) * 2 / n;
      };
    }

    const short = detector(2);
    const levels = new Float64Array(Math.floor(samples.length * 1000 / rate) - 2);
    for (let ms = 0; ms < levels.length; ms++) levels[ms] = short(ms);
    const sorted = levels.slice().sort();
    const rank = Math.min(MIN_PAIRS * TONE_WINDOW, Math.ceil(levels.length * 0.008));
    const peak = sorted[sorted.length - rank];
    const floor = middle(sorted);
    if (peak < Math.max(35, 7 * floor)) {
      throw new Error("Не слышны оба маркера. Проверьте разделение каналов и громкость.");
    }
    const threshold = Math.max(0.30 * peak, 4 * floor);
    const sustained = detector(TONE_WINDOW);
    const events = [];
    // Keep only groups with a sustained tone in the middle, rejecting short noise bursts.
    let first = 0, last = 0, count = 0;
    function finishGroup() {
      if (count < 10 || last - first < 12 || last - first > 65) return;
      const start = first + 3;
      const end = Math.min(levels.length, start + TONE_WINDOW - 1);
      let sum = 0;
      for (let i = start; i < end; i++) sum += levels[i] * levels[i];
      const rms = Math.sqrt(sum / (end - start));
      if (sustained(start) < Math.max(threshold, 0.7 * rms)) return;
      // Ignore short transients from a louder marker in the other band.
      const edge = Math.max(threshold, 0.6 * rms);
      function firstRun(from, to) {
        let run = 0;
        for (let ms = Math.max(0, from); ms <= to; ms++) {
          run = levels[ms] >= edge ? run + 1 : 0;
          if (run === 4) return ms - 3;
        }
        return -1;
      }
      const onset = firstRun(first, last);
      if (onset < 0) return;
      // Another strong edge half to one pulse earlier (24 ms + 4 ms
      // tolerance) can mean we detected a reflection instead of the onset.
      if (firstRun(onset - 28, onset - 12) >= 0) return;
      events.push(onset);
    }
    for (let ms = 0; ms < levels.length; ms++) {
      if (levels[ms] < threshold) continue;
      if (!count || ms > last + 4) {
        finishGroup();
        first = ms;
        count = 0;
      }
      last = ms;
      count++;
    }
    finishGroup();
    const times = new Set(events);
    const pulses = events.filter(t => {
      for (let dt = 985; dt <= 1015; dt++) {
        if (times.has(t + dt) || times.has(t - dt)) return true;
      }
      return false;
    });
    return { pulses, peak };
  }

  function estimate(samples, rate) {
    if (Object.prototype.toString.call(samples) !== "[object Int16Array]") throw new Error(FORMAT);
    checkLength(samples.length, rate);
    const [left, right] = FREQUENCIES.map(hz => markers(samples, rate, hz));
    if (Math.max(left.peak, right.peak) > 12 * Math.min(left.peak, right.peak)) {
      throw new Error("Слишком разная громкость двух маркеров. Выровняйте её и повторите тест.");
    }
    const pairs = [];
    for (const t of left.pulses) {
      const hits = right.pulses.filter(u => Math.abs(t - u) <= MAX_DELAY);
      if (hits.length === 1 && left.pulses.filter(v => Math.abs(v - hits[0]) <= MAX_DELAY).length === 1) {
        pairs.push({ left: t, right: hits[0] });
      }
    }
    if (pairs.length < MIN_PAIRS) {
      throw new Error("Нужно хотя бы шесть пар импульсов. Проверьте каналы и запишите все 16 секунд в тишине.");
    }
    // At a very large offset, each pulse could match the next one instead.
    const first = right.pulses[0] - left.pulses[0];
    const last = right.pulses[right.pulses.length - 1] - left.pulses[left.pulses.length - 1];
    if (first * last > 0 && Math.min(Math.abs(first), Math.abs(last)) > MAX_DELAY) {
      throw new Error("Начало и конец сигналов не совпадают. Сбросьте сдвиги и запишите весь тест без Bluetooth.");
    }
    const delays = Float64Array.from(pairs, p => p.right - p.left);
    const delay = middle(delays.sort());
    const deviations = delays.map(d => Math.abs(d - delay));
    const mad = middle(deviations.sort());
    // A regular first half alone can hide erratic or lost pulses later on.
    const expected = Math.max(left.pulses.length, right.pulses.length);
    if (mad > 8 || deviations.filter(d => d <= 15).length < Math.max(MIN_PAIRS, expected * 0.8)) {
      throw new Error("Задержка нестабильна. Запишите ещё один проход без постороннего звука.");
    }
    return { right_minus_left_ms: delay, median_deviation_ms: mad, pulses: pairs.length, pairs };
  }

  return Object.freeze({ generate, read, estimate });
})();

if (typeof module !== "undefined" && module.exports) module.exports = PairMeasure;
