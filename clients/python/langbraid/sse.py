# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 Apps That Matter
"""Server-sent events, as the server streams them, and the text they add up to."""

from __future__ import annotations

import json
from dataclasses import dataclass, field
from typing import Any, Iterable, Iterator, Optional


@dataclass(frozen=True)
class Event:
    """One event of a run.

    ``type`` is the event's type, such as ``step_finished``. Ignore types you don't know: the
    server sends new ones as LangBraid grows. ``id`` is None for ``end``, the last event of a
    stream, whose data is the run's status.
    """

    id: Optional[str]
    type: str
    data: Any

    @property
    def operation(self) -> Optional[str]:
        """The run and operation the event belongs to, as ``runId/operationId``."""
        if isinstance(self.data, dict) and "operationId" in self.data:
            return f"{self.data.get('runId')}/{self.data['operationId']}"
        return None


def parse(lines: Iterable[str]) -> Iterator[Event]:
    """Reads server-sent events from lines without their line endings.

    An event is complete at a blank line. An event that a dropped connection cut short is never
    returned, so the last ID returned is safe to reconnect with.
    """
    event_id: Optional[str] = None
    event_type = "message"
    data: list[str] = []
    for line in lines:
        if line == "":
            if data:
                text = "\n".join(data)
                try:
                    value = json.loads(text)
                except ValueError:
                    value = text
                yield Event(event_id, event_type, value)
            event_id, event_type, data = None, "message", []
            continue
        if line.startswith(":"):
            continue
        name, _, value = line.partition(":")
        if value.startswith(" "):
            value = value[1:]
        if name == "id":
            event_id = value
        elif name == "event":
            event_type = value
        elif name == "data":
            data.append(value)


@dataclass
class Texts:
    """Adds up the text of a run's messages, by operation.

    Deltas are added as they come. A ``text`` event holds a message's whole text and replaces its
    deltas, so text is never doubled when a stream reconnects.
    """

    by_operation: dict[str, str] = field(default_factory=dict)
    reasoning: dict[str, str] = field(default_factory=dict)

    def apply(self, event: Event) -> None:
        operation = event.operation
        if operation is None:
            return
        if event.type == "text_delta":
            self.by_operation[operation] = self.by_operation.get(operation, "") + event.data.get("text", "")
        elif event.type == "reasoning_delta":
            self.reasoning[operation] = self.reasoning.get(operation, "") + event.data.get("text", "")
        elif event.type == "text":
            self.by_operation[operation] = event.data.get("text", "")
        elif event.type == "reasoning":
            self.reasoning[operation] = event.data.get("text", "")
        elif event.type == "attempt_discarded":
            self.by_operation.pop(operation, None)
            self.reasoning.pop(operation, None)
