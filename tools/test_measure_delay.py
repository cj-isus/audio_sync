from array import array
from pathlib import Path
from random import Random
import tempfile
import unittest

from measure_delay import FREQUENCIES, RATE, SECONDS, estimate, generate, pulse, read


def recording(delay_ms, rate=16000, length=8, missing=None, padding=0, attenuation=2):
    data = array("h", [0]) * (rate*(length + 2 * padding))
    for i, hz in enumerate(FREQUENCIES):
        signal = pulse(rate, hz)
        for j in range(length):
            if (i,j) == missing:
                continue
            start = round(rate * (padding + j+.5 + i*delay_ms/1000))
            for n, value in enumerate(signal):
                data[start+n] += value if not i else -value // attenuation
    return data


class AcousticTest(unittest.TestCase):
    def test_wave_format_and_equal_start(self):
        with tempfile.TemporaryDirectory() as root:
            path = Path(root) / "pulses.wav"
            generate(path)
            samples,rate = read(path)
            self.assertEqual(len(samples), SECONDS*RATE)
            self.assertEqual(rate, RATE)
            self.assertLessEqual(abs(estimate(samples, rate)["right_minus_left_ms"]), 1)
            with self.assertRaises(FileExistsError):
                generate(path)

    def test_right_early(self):
        result = estimate(recording(-31),16000)
        self.assertAlmostEqual(result["right_minus_left_ms"],-31,delta=1)

    def test_external_recording_excludes_source_even_with_metadata(self):
        with tempfile.TemporaryDirectory() as root:
            path = Path(root) / "pulses.wav"
            generate(path)
            with self.assertRaisesRegex(ValueError, "исходный"):
                read(path, reject_source=True)
            original = path.read_bytes()
            junk = b"JUNK" + (3).to_bytes(4, "little") + b"abc\0"
            body = original[8:12] + junk + original[12:]
            path.write_bytes(b"RIFF" + len(body).to_bytes(4, "little") + body)
            with self.assertRaisesRegex(ValueError, "исходный"):
                read(path, reject_source=True)

    def test_unstable_second_half_with_a_steady_first_half(self):
        samples = recording(18, length=7)
        for delay in [52, 92, 55, 80, 40, 74, 45, 91, 55]:
            samples.extend(recording(delay, length=1))
        with self.assertRaisesRegex(ValueError, "нестабильна"):
            estimate(samples, 16000)

    def test_quieter_right_pulse_close_to_either_edge_of_left_pulse(self):
        for delay in (4, 26):
            with self.subTest(delay=delay):
                result = estimate(recording(delay, attenuation=5), 16000)
                self.assertAlmostEqual(result["right_minus_left_ms"], delay, delta=1)
                self.assertEqual(result["pulses"], 8)

    def test_do_not_match_the_adjacent_second_at_a_large_lag(self):
        for delay in (-710, 710):
            with self.subTest(delay=delay), self.assertRaisesRegex(ValueError, "Начало и конец"):
                estimate(recording(delay, padding=1), 16000)

    def test_short_tone_followed_by_a_strong_echo_is_ambiguous(self):
        samples = recording(44)
        early = pulse(16000, FREQUENCIES[0])[:128]
        for second in range(8):
            start = second * 16000 + 8000 - 352
            samples[start:start + len(early)] = early
        with self.assertRaises(ValueError):
            estimate(samples, 16000)

    def test_right_late_with_one_lost_marker(self):
        result = estimate(recording(87,44100,missing=(1,3)),44100)
        self.assertAlmostEqual(result["right_minus_left_ms"],87,delta=1)
        self.assertEqual(result["pulses"],7)

    def test_full_train_in_one_minute_recording(self):
        padding = array("h", [0]) * (16000 * 22)
        samples = padding + recording(23, length=16) + padding
        result = estimate(samples, 16000)
        self.assertAlmostEqual(result["right_minus_left_ms"], 23, delta=1)
        self.assertEqual(result["pulses"], 16)

    def test_minimum_six_pairs_with_background_noise(self):
        rng = Random(727)
        samples = array("h", (v + rng.randint(-350, 350) for v in recording(-43, length=6)))
        result = estimate(samples, 16000)
        self.assertAlmostEqual(result["right_minus_left_ms"], -43, delta=1)
        self.assertEqual(result["pulses"], 6)

    def test_reject_just_five_pairs(self):
        with self.assertRaises(ValueError):
            estimate(recording(19, length=6, missing=(1, 3)), 16000)

    def test_reject_changing_delay(self):
        samples = recording(80, length=4) + recording(15, length=4)
        with self.assertRaisesRegex(ValueError, "нестабильна"):
            estimate(samples, 16000)

    def test_reject_background_noise(self):
        rng = Random(969)
        samples = array("h", (rng.randint(-3200, 3200) for _ in range(16000 * 8)))
        with self.assertRaises(ValueError):
            estimate(samples, 16000)

    def test_reject_noise_bursts_matching_pulse_timing(self):
        # A periodic sound can have energy in both bands without either test tone.
        rng = Random(9678)
        samples = array("h", [0]) * (16000 * 8)
        for second in range(8):
            start = second * 16000 + 8000
            for j in range(384):
                samples[start+j] = rng.randint(-3000, 3000)
        with self.assertRaises(ValueError):
            estimate(samples, 16000)

    def test_reject_silence(self):
        with self.assertRaises(ValueError):
            estimate(array("h", [0]) * (16000*6),16000)

    def test_reject_single_speaker(self):
        samples = recording(60)
        for j in range(8):
            start = round(16000*(j+.55))
            samples[start:start+800] = array("h",[0])*800
        with self.assertRaises(ValueError):
            estimate(samples,16000)


if __name__ == "__main__":
    unittest.main()
