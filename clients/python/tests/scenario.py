# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 Apps That Matter
"""The v0.2.0 M3 exit scenario, against a running server.

A Python program starts a graph, streams it, loses its connection, reconnects, approves a step
and reads the run record, without duplicating the run. Another user can't read or approve the
run. LangbraidServer's PythonClientTest starts the server, runs this and checks the server side.

Needs LANGBRAID_URL, ALICE_TOKEN and BOB_TOKEN. Prints the run's ID.
"""

import os
import sys

from langbraid import Client, Conflict, NotFound


def check(condition, message):
    if not condition:
        sys.exit("FAILED: " + message)


def main():
    url = os.environ["LANGBRAID_URL"]
    alice = Client(url, token=os.environ["ALICE_TOKEN"])
    bob = Client(url, token=os.environ["BOB_TOKEN"])
    order = {"item": "tea", "draft": "", "notes": []}

    # Start, and stream until the draft is done.
    run = alice.start("orders", order, idempotency_key="order-42")
    run_id = run["id"]
    stream = alice.events(run_id)
    seen = []
    for event in stream:
        seen.append(event)
        if event.type == "step_finished" and event.data.get("node") == "draft":
            break
    # Lose the connection. The run carries on.
    stream.close()
    last = stream.last_event_id
    check(last is not None, "no events before the connection dropped")

    # Retrying the start returns the same run.
    retried = alice.start("orders", order, idempotency_key="order-42")
    check(retried["id"] == run_id, "a retried start made another run")

    # Another user can't see the run, or tell it exists.
    for attempt in (lambda: bob.get(run_id), lambda: list(bob.events(run_id)),
                    lambda: bob.record(run_id), lambda: bob.pending(run_id)):
        try:
            attempt()
            check(False, "bob could read alice's run")
        except NotFound:
            pass

    # Reconnect after the last event received, and follow the run until it pauses.
    rest = alice.events(run_id, after=last)
    later = list(rest)
    check(rest.run["status"] == "awaiting_decision", f"the run is {rest.run['status']}")
    ids = [e.id for e in seen + later]
    check(len(ids) == len(set(ids)), f"an event came twice: {ids}")
    texts = stream.texts.by_operation | rest.texts.by_operation
    check(list(texts.values()) == ["Two pots of tea"], f"the text is {texts}")

    pending = rest.run["pending"]
    check([p["tool"] for p in pending] == ["send"], f"waiting for {pending}")
    call_id = pending[0]["callId"]

    # Bob can't approve it either.
    try:
        bob.approve(run_id, call_id)
        check(False, "bob approved alice's run")
    except NotFound:
        pass

    # Alice approves, and follows the run to its end.
    alice.approve(run_id, call_id, reason="Looks right")
    done = alice.events(run_id, after=rest.last_event_id)
    for _ in done:
        pass
    check(done.run["status"] == "completed", f"the run is {done.run['status']}")
    check(done.run["output"]["value"]["notes"] == ["checked", "sent"], str(done.run))
    try:
        alice.approve(run_id, call_id)
        check(False, "the same decision was taken twice")
    except Conflict:
        pass

    # The run record says who approved, from authentication.
    record = alice.record(run_id)
    check(record["run"]["status"] == "completed", "the record is not complete")
    steps = [op for op in record["operations"] if op.get("type") == "step"]
    send = [op for op in steps if op.get("node") == "send"]
    check(send and send[0]["decision"]["decidedBy"] == "alice", f"send was {send}")
    check("step send" in alice.timeline(run_id), "the timeline has no send step")
    check(alice.run_graph(run_id, mermaid=True).startswith("flowchart"), "no Mermaid graph")

    print(run_id)


if __name__ == "__main__":
    main()
