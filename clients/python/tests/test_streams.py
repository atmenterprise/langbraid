# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 Apps That Matter
"""The client reads every shared stream example in spec/streams as it says."""

import json
import pathlib
import unittest

from langbraid import Texts, parse

STREAMS = pathlib.Path(__file__).resolve().parents[3] / "spec" / "streams"


class SharedStreams(unittest.TestCase):

    def test_there_are_examples(self):
        self.assertGreaterEqual(len(list(STREAMS.glob("*.sse"))), 4)

    def test_every_example(self):
        for sse in sorted(STREAMS.glob("*.sse")):
            with self.subTest(sse.name):
                expected = json.loads(sse.with_suffix(".expected.json").read_text())
                # A file that doesn't end with a blank line was cut short.
                lines = sse.read_text().split("\n")
                events = list(parse(lines))
                self.assertEqual(
                    [{"id": e["id"], "type": e["type"]} for e in expected["events"]],
                    [{"id": e.id, "type": e.type} for e in events])
                for want, got in zip(expected["events"], events):
                    if "data" in want:
                        self.assertEqual(want["data"], got.data)
                texts = Texts()
                last = None
                end = None
                for event in events:
                    if event.type == "end":
                        end = event.data
                        continue
                    texts.apply(event)
                    if event.id is not None:
                        last = event.id
                self.assertEqual(expected["lastEventId"], last)
                self.assertEqual(expected["texts"], texts.by_operation)
                if expected["end"] is None:
                    self.assertIsNone(end)
                else:
                    for name, value in expected["end"].items():
                        self.assertEqual(value, end[name])


if __name__ == "__main__":
    unittest.main()
