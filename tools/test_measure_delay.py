from array import array
from pathlib import Path
import tempfile
import unittest

from measure_delay import FREQUENCIES, RATE, SECONDS, estimate, generate, pulse, read


def recording(delay_ms, rate=16000, length=8, missing=None):
    data = array("h", [0]) * (rate*length)
    for i, hz in enumerate(FREQUENCIES):
        signal = pulse(rate, hz)
        for j in range(length):
            if (i,j) == missing:
                continue
            start = round(rate * (j+.5 + i*delay_ms/1000))
            for n, value in enumerate(signal):
                data[start+n] += value if not i else -value // 2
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

    def test_right_late_with_one_lost_marker(self):
        result = estimate(recording(87,44100,missing=(1,3)),44100)
        self.assertAlmostEqual(result["right_minus_left_ms"],87,delta=1)
        self.assertEqual(result["pulses"],7)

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
