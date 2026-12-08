#!/usr/bin/env python3
"""Pure fixture tests for combined verdict arithmetic; starts no codecs or sockets."""
import importlib.util
import unittest
from pathlib import Path

spec = importlib.util.spec_from_file_location("combined", Path(__file__).with_name("combined-media-reference.py"))
c = importlib.util.module_from_spec(spec)
spec.loader.exec_module(c)


def gb(start=1000000, end=1300100):
    return "\n".join(f"GB device={name} decoded=7658 packets=75852 gaps=0 maxDecodeGapMs=534 "
                     f"bitrateMbps=2.029 teardown=PASS" for name in sorted(c.GB_IDS)) + (
        f"\nGB common decoder window epochMs={start}..{end}\n"
        f"PASS GB FORMAL half: streams=16 commonDecodeSeconds={(end-start)/1000:.3f} 1080p25; released=16\n")


def onvif(start=1000, end=1480):
    return {"pass": True, "scope": "ONVIF-only synthetic capacity",
            "routes": {name: {"codec": "h264", "width": 1920, "height": 1080,
                              "decodedFrames": 12000, "durationSeconds": 480,
                              "decodeFps": 25.0, "maxFrameProgressGapSeconds": .55,
                              "receivedBitsPerSecond": 2150000} for name in c.ONVIF_IDS},
            "teardown": {"udpAndSoap": 16, "rtsp404": 16, "relayClosed": True},
            "commonStartEpoch": start, "commonEndEpoch": end, "commonSeconds": end-start}


class Combined(unittest.TestCase):
    def test_intersection_above_threshold_is_accepted(self):
        report = c.verify(gb(), onvif(), 0, 0)
        self.assertEqual(report["commonDecodeSeconds"], "300.1")
        self.assertTrue(report["pass"])

    def test_disjoint_or_short_overlap_not_pass_even_if_both_formal(self):
        for start in [1000.101, 1100, 2100]:
            with self.assertRaisesRegex(RuntimeError, "overlap"):
                c.verify(gb(), onvif(start, start + 480), 0, 0)

    def test_nonzero_exit_and_teardown_fail(self):
        with self.assertRaisesRegex(RuntimeError, "exits"):
            c.verify(gb(), onvif(), 0, 2)
        evidence = onvif()
        evidence["teardown"]["rtsp404"] = 15
        with self.assertRaisesRegex(RuntimeError, "teardown"):
            c.verify(gb(), evidence, 0, 0)

    def test_bad_stream_and_preflight_evidence_fail(self):
        evidence = onvif()
        evidence["routes"]["onvif-1"]["maxFrameProgressGapSeconds"] = 3
        with self.assertRaisesRegex(RuntimeError, "metrics"):
            c.verify(gb(), evidence, 0, 0)
        evidence["scope"] = "preflight only"
        with self.assertRaisesRegex(RuntimeError, "preflight"):
            c.verify(gb(), evidence, 0, 0)
        with self.assertRaisesRegex(RuntimeError, "metrics"):
            c.verify(gb().replace("gaps=0", "gaps=1", 1), onvif(), 0, 0)


if __name__ == "__main__":
    unittest.main()
