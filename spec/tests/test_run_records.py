# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 Apps That Matter
"""Finds the cause of each run in langbraid-test/target/run-records from its record alone.

RunRecordCasesTest writes the records. Run it first:

    mvn -pl langbraid-test -am test -Dtest=RunRecordCasesTest -Dsurefire.failIfNoSpecifiedTests=false
    python3 -m unittest discover -s spec/tests -v

Without the records the tests are skipped, unless LANGBRAID_RUN_RECORDS=required.
"""

from __future__ import annotations

import os
import unittest
from pathlib import Path

from run_record_causes import explain, load

RECORDS = Path(__file__).resolve().parents[2] / "langbraid-test" / "target" / "run-records"


class RunRecordCausesTest(unittest.TestCase):

    def causes(self, name: str) -> list[str]:
        path = RECORDS / f"{name}.json"
        if not path.exists():
            if os.environ.get("LANGBRAID_RUN_RECORDS") == "required":
                self.fail(f"{path} is missing: run RunRecordCasesTest first")
            self.skipTest(f"{path} is missing: run RunRecordCasesTest first")
        return explain(load(path))

    def test_a_rejection(self) -> None:
        self.assertEqual(
            ["Tool send was rejected by user-17: 'wrong customer'."],
            self.causes("rejected-tool"),
        )

    def test_a_reached_limit(self) -> None:
        self.assertEqual(
            ["The run reached its model_calls limit: used 2 of 2."],
            self.causes("reached-limit"),
        )

    def test_a_reached_context_limit(self) -> None:
        causes = self.causes("context-limit")
        self.assertEqual(1, len(causes), causes)
        self.assertRegex(causes[0], r"The run reached its context limit: used \d+ of 250\.")

    def test_a_summarised_conversation(self) -> None:
        self.assertEqual(
            [
                "The conversation came close to its context budget, so older messages were"
                " replaced by a summary: 'Order 7 was shipped.'."
            ],
            self.causes("summarised-conversation"),
        )

    def test_a_loaded_skill(self) -> None:
        self.assertEqual([], self.causes("loaded-skill"))
        self.assertEqual(
            [
                "The model only accepts tools at the start of a conversation, so the run went on"
                " without its earlier reasoning when tools were added."
            ],
            self.causes("loaded-skill-in-a-new-segment"),
        )

    def test_chosen_tools(self) -> None:
        self.assertEqual([], self.causes("found-tools"))
        self.assertEqual([], self.causes("chosen-tools"))

    def test_a_failed_tool(self) -> None:
        self.assertEqual(
            ["Tool send failed: 'send failed: mail server refused the connection'."],
            self.causes("failed-tool"),
        )

    def test_an_interrupted_tool(self) -> None:
        self.assertEqual(
            ["Tool send was interrupted: the run ended while it ran, so its outcome is unknown."],
            self.causes("interrupted-tool"),
        )

    def test_a_tool_running_when_the_process_died(self) -> None:
        self.assertEqual(
            [
                "Tool send was running when the run stopped, so its outcome is unknown,"
                " and a person must decide whether it runs again."
            ],
            self.causes("outcome-unknown"),
        )

    def test_a_fallback(self) -> None:
        self.assertEqual(
            [
                "Model example/first-model failed with '529 overloaded',"
                " so example/backup-model was used instead."
            ],
            self.causes("fallback"),
        )

    def test_an_unexpected_route(self) -> None:
        self.assertEqual(
            [
                "Step check (1:check) routed to publish, not draft, from the state"
                ' {"draft": "A rough draft", "score": 13}.'
            ],
            self.causes("unexpected-route"),
        )


if __name__ == "__main__":
    unittest.main()
