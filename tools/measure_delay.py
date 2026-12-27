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


def pulse(rate: int, frequency: int) -> array:
    length = round(rate * .024)
    edge = round(rate * .002)
    return array("h", (round(4100 * min(1, i / edge, (length - i - 1) / edge)
                             * math.sin(2 * math.pi * i * frequency / rate))
                       for i in range(length)))


def generate(path: Path) -> None:
    samples = array("h", [0]) * (RATE * 2)
    for channel, frequency in enumerate(FREQUENCIES):
        data = pulse(RATE, frequency)
        start = RATE + channel
        samples[start:start + 2 * len(data):2] = data
    if sys.byteorder != "little":
        samples.byteswap()
    # Do not silently overwrite an existing recording.
    with path.open("xb") as target, wave.open(target, "wb") as output:
        output.setparams((2, 2, RATE, 0, "NONE", "not compressed"))
        for _ in range(SECONDS):
            output.writeframes(samples.tobytes())


def read(path: Path) -> tuple[array, int]:
    with wave.open(str(path), "rb") as source:
        rate, frames = source.getframerate(), source.getnframes()
        channels = source.getnchannels()
        if (source.getsampwidth() != 2 or channels not in (1, 2)
                or source.getcomptype() != "NONE" or rate not in (16000, 32000, 44100, 48000)):
            raise ValueError("Нужен PCM WAV 16 бит, моно или стерео, 16, 32, 44,1 или 48 кГц.")
        if not 6 * rate <= frames <= 60 * rate:
            raise ValueError("Запишите от 6 до 60 секунд с проверочными импульсами.")
        data = array("h", source.readframes(frames))
        if sys.byteorder != "little":
            data.byteswap()
        if len(data) != frames * channels:
            raise ValueError("Файл прочитан не полностью.")
        if channels == 2:
            data = array("h", ((l + r) // 2 for l, r in zip(data[::2], data[1::2])))
        return data, rate


def markers(samples: array, rate: int, frequency: int) -> tuple[list[float], float]:
    # 2 ms windows cover integer periods for both frequencies at 16/32/48 kHz.
    # Sliding quadrature detector, 1 ms hop. No reliance on waveform polarity.
    n = round(rate / 500)
    c = [math.cos(2 * math.pi * i * frequency / rate) for i in range(n)]
    s = [math.sin(2 * math.pi * i * frequency / rate) for i in range(n)]
    levels = []
    for ms in range(len(samples) * 1000 // rate - 2):
        j = round(ms * rate / 1000)
        block = samples[j:j+n]
        x = sum(v * w for v, w in zip(block, c))
        y = sum(v * w for v, w in zip(block, s))
        levels.append(math.hypot(x, y) * 2 / n)
    peak = sorted(levels)[int(len(levels)*.992)]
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
    # Reject isolated clicks, continuous tones and long speech segments.
    events = [float(g[0]) for g in groups if 10 <= len(g) and 12 <= g[-1]-g[0] <= 65]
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
        hits = [u for u in right if abs(t-u) <= 350]
        if len(hits) == 1 and sum(abs(v-hits[0]) <= 350 for v in left) == 1:
            pairs.append(hits[0]-t)
    if len(pairs) < 6:
        raise ValueError("Недостаточно однозначных импульсов. Проверьте каналы, запись и фоновый шум.")
    delay = statistics.median(pairs)
    mad = statistics.median(abs(x-delay) for x in pairs)
    if mad > 8 or sum(abs(x-delay) <= 15 for x in pairs) < len(pairs) * .8:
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
    result = estimate(*read(args.read))
    d = result["right_minus_left_ms"]
    print(f"Пар импульсов — {result['pulses']}. Правый минус левый — {d:+.1f} мс.")
    print(f"Медианное отклонение — {result['median_deviation_ms']:.1f} мс. Шаг оценки — около 1 мс.")
    if abs(d) <= max(2, 2 * result["median_deviation_ms"]):
        print("Разница мала относительно разброса. Проверьте результат на слух.")
    else:
        side = "левом" if d > 0 else "правом"
        print(f"Раньше звучит маркер на {side} телефоне. Попробуйте увеличить там сдвиг на {round(abs(d))} мс.")
        if abs(d) > 250:
            print("Разделите поправку между телефонами, если диапазона одного не хватает.")
    print("Оценка включает путь звука до микрофона. После изменения настройки повторите проверку.")


if __name__ == "__main__":
    try:
        main()
    except (ValueError, EOFError, wave.Error, OSError) as exc:
        sys.exit(f"Проверка не удалась. {exc or 'Проверьте WAV-файл.'}")
