# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 Apps That Matter
"""Finds why a run went the way it did, using only its run record.

Written against spec/run-record.schema.json with the standard library alone, to show that the
record is enough to explain a run without LangBraid or Java.
"""

from __future__ import annotations

import json
from pathlib import Path
from typing import Any


def load(path: Path) -> dict[str, Any]:
    with path.open(encoding="utf-8") as file:
        return json.load(file)


def value(captured: dict[str, Any] | None) -> Any:
    """The value of a captured field, or why it isn't there."""
    if not captured:
        return None
    if captured.get("state") == "recorded":
        return captured.get("value")
    return f"[{captured.get('state')}: {captured.get('reason')}]"


def explain(record: dict[str, Any]) -> list[str]:
    """One sentence for each thing in the run that a person may want to know about."""
    run = record["run"]
    causes: list[str] = []
    limit = run.get("limit")
    if run["status"] == "limit_reached" and limit:
        causes.append(
            f"The run reached its {limit['name']} limit: used {limit['used']}"
            f" of {limit['allowed']}."
        )
    for segment in run.get("segments", []):
        causes.extend(_segment(segment))
    for operation in record["operations"]:
        kind = operation.get("type")
        if kind == "model_call":
            causes.extend(_model_call(operation))
        elif kind == "tool_call":
            causes.extend(_waiting_or_ended(operation, f"Tool {operation['tool']}"))
        elif kind == "step":
            causes.extend(_step(operation))
    return causes


def _segment(segment: dict[str, Any]) -> list[str]:
    if segment["reason"] == "context" and "summary" in segment:
        return [
            "The conversation came close to its context budget, so older messages were replaced"
            f" by a summary: {value(segment['summary'])!r}."
        ]
    if segment["reason"] == "agent_changed":
        return ["The run went on with a changed agent, without its earlier reasoning."]
    if segment["reason"] == "tools_added":
        return [
            "The model only accepts tools at the start of a conversation, so the run went on"
            " without its earlier reasoning when tools were added."
        ]
    return []


def _model_call(call: dict[str, Any]) -> list[str]:
    causes = []
    for fallback in call.get("fallbacks", []):
        source, target = fallback["from"], fallback["to"]
        causes.append(
            f"Model {source['provider']}/{source['model']} failed with"
            f" {value(fallback['reason'])!r}, so {target['provider']}/{target['model']}"
            " was used instead."
        )
    return causes


def _waiting_or_ended(operation: dict[str, Any], name: str) -> list[str]:
    status = operation.get("status")
    decision = operation.get("decision")
    if status == "rejected" and decision:
        return [
            f"{name} was rejected by {decision['decidedBy']}:"
            f" {value(decision.get('reason'))!r}."
        ]
    if status == "failed":
        detail = value(operation.get("result")) or value(operation.get("error"))
        return [f"{name} failed: {detail!r}."]
    if status == "interrupted":
        return [f"{name} was interrupted: the run ended while it ran, so its outcome is unknown."]
    if status == "awaiting_decision" and operation.get("decisionReason") == "outcome_unknown":
        return [
            f"{name} was running when the run stopped, so its outcome is unknown,"
            " and a person must decide whether it runs again."
        ]
    return []


def _step(step: dict[str, Any]) -> list[str]:
    causes = _waiting_or_ended(step, f"Step {step['node']} ({step['path']})")
    route = step.get("route")
    if route:
        others = [target for target in route["targets"] if target != step["next"]]
        causes.append(
            f"Step {step['node']} ({step['path']}) routed to {step['next']}, not"
            f" {' or '.join(others)}, from the state {json.dumps(value(step.get('output')))}."
        )
    return causes


if __name__ == "__main__":
    import sys

    for argument in sys.argv[1:]:
        print(f"{argument}:")
        for cause in explain(load(Path(argument))):
            print(f"  {cause}")
