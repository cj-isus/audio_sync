"""Make paired stereo test pulses and estimate the output difference in an external WAV.

No microphone access, network access or third-party packages. Results include the
acoustic path to the recorder. They cannot establish an absolute device latency.
"""
from __future__ import annotations

import argparse
from array import array
import math
from pathlib import Path
import statistics
import sys
import wave

RATE = 48000
SECONDS = 16
FREQUENCIES = (1500, 2500)
MIN_PAIRS = 6
TONE_WINDOW_MS = 16
MAX_DELAY_MS = 350


def pulse(rate: int, frequency: int) -> array:
    length = round(rate * .024)
    edge = round(rate * .002)
    return array("h", (round(4100 * min(1, i / edge, (length - i - 1) / edge)
                             * math.sin(2 * math.pi * i * frequency / rate))
                       for i in range(length)))


def reference_second() -> bytes:
    samples = array("h", [0]) * (RATE * 2)
    for channel, frequency in enumerate(FREQUENCIES):
        data = pulse(RATE, frequency)
        start = RATE + channel
        samples[start:start + 2 * len(data):2] = data
    if sys.byteorder != "little":
        samples.byteswap()
    return samples.tobytes()


def generate(path: Path) -> None:
    data = reference_second()
    # Do not silently overwrite an existing recording.
    with path.open("xb") as target, wave.open(target, "wb") as output:
        output.setparams((2, 2, RATE, 0, "NONE", "not compressed"))
        for _ in range(SECONDS):
            output.writeframes(data)


def read(path: Path, *, reject_source: bool = False) -> tuple[array, int]:
    with wave.open(str(path), "rb") as source:
        rate, frames = source.getframerate(), source.getnframes()
        channels = source.getnchannels()
        if (source.getsampwidth() != 2 or channels not in (1, 2)
                or source.getcomptype() != "NONE" or rate not in (16000, 32000, 44100, 48000)):
            raise ValueError("Нужен PCM WAV 16 бит, моно или стерео, 16, 32, 44,1 или 48 кГц.")
        if not 6 * rate <= frames <= 60 * rate:
            raise ValueError("Запишите от 6 до 60 секунд с проверочными импульсами.")
        raw = source.readframes(frames)
        # A file manager may have changed the header or added metadata.
        if (reject_source and channels == 2 and rate == RATE and frames == SECONDS * RATE
                and raw == reference_second() * SECONDS):
            raise ValueError("Это исходный сигнал. Выберите запись обоих динамиков с отдельного диктофона.")
        data = array("h", raw)
        if sys.byteorder != "little":
            data.byteswap()
        if len(data) != frames * channels:
            raise ValueError("Файл прочитан не полностью.")
        if channels == 2:
            data = array("h", ((l + r) // 2 for l, r in zip(data[::2], data[1::2])))
        return data, rate


def markers(samples: array, rate: int, frequency: int) -> tuple[list[float], float]:
    # Quadrature detection is independent of polarity and starting phase.
    def detector(window_ms: int):
        n = round(rate * window_ms / 1000)
        c = [math.cos(2 * math.pi * i * frequency / rate) for i in range(n)]
        s = [math.sin(2 * math.pi * i * frequency / rate) for i in range(n)]

        def amplitude(ms: int) -> float:
            j = round(ms * rate / 1000)
            block = samples[j:j+n]
            if len(block) != n:
                return 0.0
            x = sum(v * w for v, w in zip(block, c))
            y = sum(v * w for v, w in zip(block, s))
            return math.hypot(x, y) * 2 / n

        return amplitude

    # Locate edges with 2 ms windows at a 1 ms hop. Even in a 60 s recording
    # use at most the steady part of six 24 ms pulses to estimate the peak.
    short = detector(2)
    levels = [short(ms) for ms in range(len(samples) * 1000 // rate - 2)]
    if not levels:
        raise ValueError("Запись слишком короткая.")
    rank = min(MIN_PAIRS * TONE_WINDOW_MS, math.ceil(len(levels) * .008))
    peak = sorted(levels)[-rank]
    floor = statistics.median(levels)
    if peak < max(35, 7*floor):
        raise ValueError("Не слышны оба маркера. Проверьте разделение каналов и громкость.")
    threshold = max(.30 * peak, 4 * floor)
    groups = []
    for ms, level in enumerate(levels):
        if level >= threshold:
            if not groups or ms > groups[-1][-1] + 4:
                groups.append([ms])
            else:
                groups[-1].append(ms)
    # Even regular noise bursts can excite both bands. A real pulse sustains
    # its phase through the middle 16 ms, preserving the narrow-band amplitude.
    sustained = detector(TONE_WINDOW_MS)
    def first_run(lo: int, hi: int, edge: float) -> int:
        run = 0
        for ms in range(max(0, lo), hi + 1):
            run = run + 1 if levels[ms] >= edge else 0
            if run == 4:
                return ms - 3
        return -1

    events = []
    for group in groups:
        if len(group) < 10 or not 12 <= group[-1] - group[0] <= 65:
            continue
        start = group[0] + 3
        middle = levels[start:start + TONE_WINDOW_MS - 1]
        rms = math.sqrt(sum(x*x for x in middle) / len(middle))
        if sustained(start) < max(threshold, .7 * rms):
            continue
        # A louder marker in the other band can cause a short transient.
        # Locate a sustained edge relative to the level of this pulse.
        edge = max(threshold, .6 * rms)
        onset = first_run(group[0], group[-1], edge)
        # A sustained edge half to one pulse earlier (24 ms + 4 ms tolerance)
        # can indicate a reflected tail rather than the direct signal.
        if onset >= 0 and first_run(onset - 28, onset - 12, edge) < 0:
            events.append(float(onset))
    # Only keep repeated markers about a second apart.
    times = set(events)
    return [t for t in events if any(t + dt in times or t - dt in times
                                      for dt in range(985, 1016))], peak


def estimate(samples: array, rate: int) -> dict:
    left, lp = markers(samples, rate, FREQUENCIES[0])
    right, rp = markers(samples, rate, FREQUENCIES[1])
    if max(lp,rp) > min(lp,rp) * 12:
        raise ValueError("Слишком разная громкость двух маркеров. Выровняйте её и повторите тест.")
    pairs = []
    for t in left:
        hits = [u for u in right if abs(t-u) <= MAX_DELAY_MS]
        if len(hits) == 1 and sum(abs(v-hits[0]) <= MAX_DELAY_MS for v in left) == 1:
            pairs.append(hits[0]-t)
    if len(pairs) < MIN_PAIRS:
        raise ValueError("Нужно хотя бы шесть пар импульсов. Проверьте каналы и запишите все 16 секунд в тишине.")
    # For a full recording, a large lag can pair a pulse with the next second.
    # Reject an unmatched lead on one side and an unmatched tail on the other.
    first = right[0] - left[0]
    last = right[-1] - left[-1]
    if first * last > 0 and min(abs(first), abs(last)) > MAX_DELAY_MS:
        raise ValueError("Начало и конец сигналов не совпадают. Сбросьте сдвиги и запишите весь тест без Bluetooth.")
    delay = statistics.median(pairs)
    mad = statistics.median(abs(x-delay) for x in pairs)
    consistent = sum(abs(x-delay) <= 15 for x in pairs)
    # Include pulses whose counterpart stopped following the 1 Hz rhythm.
    if mad > 8 or consistent < max(MIN_PAIRS, max(len(left), len(right)) * .8):
        raise ValueError("Задержка нестабильна. Запишите ещё один проход без постороннего звука.")
    return {"right_minus_left_ms": delay, "median_deviation_ms": mad, "pulses": len(pairs)}


def main() -> None:
    parser = argparse.ArgumentParser(description="Сравнить звук двух динамиков по внешней записи.")
    group = parser.add_mutually_exclusive_group(required=True)
    group.add_argument("--make", type=Path, help="Создать тестовый стереофайл WAV")
    group.add_argument("--read", type=Path, help="Измерить внешнюю запись WAV")
    args = parser.parse_args()
    if args.make:
        generate(args.make)
        print("Готов тест на 16 секунд. Выберите левый канал на первом телефоне, правый на втором.")
        return
    result = estimate(*read(args.read, reject_source=True))
    d = result["right_minus_left_ms"]
    print(f"Пар импульсов — {result['pulses']}. Правый минус левый — {d:+.1f} мс.")
    print(f"Медианное отклонение — {result['median_deviation_ms']:.1f} мс. Шаг оценки — около 1 мс.")
    if abs(d) <= max(2, 2 * result["median_deviation_ms"]):
        print("Разница мала. Проверьте на слух, что каждый телефон играет только свой канал.")
    else:
        early, late = ("левом", "правом") if d > 0 else ("правом", "левом")
        correction = round(abs(d))
        if correction <= 250:
            print(f"Раньше звучит маркер на {early} телефоне. Попробуйте увеличить там сдвиг на {correction} мс.")
        else:
            half = correction // 2
            print(f"При нулевых сдвигах задайте +{half} мс на {early} телефоне и -{correction - half} мс на {late}.")
    print("Оценка включает путь звука до микрофона. После изменения настройки повторите проверку.")


if __name__ == "__main__":
    try:
        main()
    except (ValueError, EOFError, wave.Error, OSError) as exc:
        sys.exit(f"Проверка не удалась. {exc or 'Проверьте WAV-файл.'}")
