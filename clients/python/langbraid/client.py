# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 Apps That Matter
"""A client for the LangBraid server, using only the standard library."""

from __future__ import annotations

import json
import socket
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from typing import Any, Iterator, Optional

from .errors import LangbraidError, error_for

try:  # Optional: with OpenTelemetry installed, runs join the caller's trace.
    from opentelemetry import propagate as _propagate
except ImportError:  # pragma: no cover - depends on what is installed
    _propagate = None
from .sse import Event, Texts, parse

FINISHED = frozenset({"completed", "limit_reached", "failed", "cancelled"})
_LOCAL_HOSTS = frozenset({"localhost", "127.0.0.1", "::1"})


class _NoRedirects(urllib.request.HTTPRedirectHandler):
    """urllib would send the token on to wherever a redirect points, so redirects are errors."""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


_OPENER = urllib.request.build_opener(_NoRedirects)


class Client:
    """Talks to a LangBraid server as one user.

    >>> client = Client("http://127.0.0.1:8080", token="...")
    >>> run = client.start("orders", {"item": "tea", "draft": "", "notes": []})
    >>> for event in client.events(run["id"]):
    ...     print(event.type)
    """

    def __init__(self, base_url: str, token: Optional[str] = None, timeout: float = 30.0,
                 stream_timeout: float = 60.0, allow_insecure: bool = False):
        """
        :param token: sent as a bearer token. Only over HTTPS, or HTTP to the local machine,
            unless ``allow_insecure`` is set.
        :param timeout: seconds to wait for an answer
        :param stream_timeout: seconds a stream may be quiet. The server sends a comment every
            15 seconds while a run runs, so this only ends streams whose connection is lost.
        """
        parsed = urllib.parse.urlsplit(base_url)
        if parsed.scheme not in ("http", "https"):
            raise ValueError(f"Not an HTTP URL: {base_url}")
        if (token and parsed.scheme == "http" and parsed.hostname not in _LOCAL_HOSTS
                and not allow_insecure):
            raise ValueError("A token would be sent unencrypted; use https, "
                             "or pass allow_insecure=True")
        self.base_url = base_url.rstrip("/")
        self.token = token
        self.timeout = timeout
        self.stream_timeout = stream_timeout

    # Runs

    def targets(self) -> list[dict]:
        """The agents and graphs this user may start."""
        return self._json("GET", "/v1/targets")

    def start(self, target: str, input: Any, idempotency_key: Optional[str] = None,
              retries: int = 3, conversation: Optional[str] = None) -> dict:
        """Starts a run and returns it.

        A new idempotency key is made if none is given, and connection failures are retried
        with it, so a run is started once even if an answer is lost. Pass your own key to retry
        across processes.

        :param conversation: makes the run the next turn of this conversation, or its first. You
            choose the ID, such as ``str(uuid.uuid4())``. Only agents take part in conversations.
        :raises ConversationBusy: if the conversation's latest turn hasn't finished
        """
        key = idempotency_key or str(uuid.uuid4())
        body = {"target": target, "input": input}
        if conversation is not None:
            body["conversation"] = conversation
        for attempt in range(retries + 1):
            try:
                return self._json("POST", "/v1/runs", body, {"Idempotency-Key": key})
            except (urllib.error.URLError, ConnectionError, socket.timeout):
                if attempt == retries:
                    raise
                time.sleep(0.2 * 2 ** attempt)
        raise AssertionError("unreachable")

    def get(self, run_id: str) -> dict:
        """The run's status: ``running``, ``awaiting_decision``, ``completed``, ``interrupted``
        and so on, with what it waits for or its output."""
        return self._json("GET", f"/v1/runs/{_quote(run_id)}")

    def wait(self, run_id: str, timeout: float = 60.0) -> dict:
        """Follows the run's events until it stops running, and returns its status."""
        deadline = time.monotonic() + timeout
        stream = self.events(run_id)
        for _ in stream:
            if time.monotonic() > deadline:
                stream.close()
                raise TimeoutError(f"Run {run_id} is still running")
        return stream.run or self.get(run_id)

    def resume(self, run_id: str) -> dict:
        """Continues a run whose status is ``interrupted``: the server stopped while it ran."""
        return self._json("POST", f"/v1/runs/{_quote(run_id)}/resume")

    def cancel(self, run_id: str) -> dict:
        """Asks a running run to stop, or gives up a conversation's turn that is paused or
        interrupted."""
        return self._json("POST", f"/v1/runs/{_quote(run_id)}/cancel")

    # Conversations

    def conversation(self, conversation_id: str) -> dict:
        """The conversation: its ``turns`` are runs, oldest first, each with its ``input``."""
        return self._json("GET", f"/v1/conversations/{_quote(conversation_id)}")

    def delete_conversation(self, conversation_id: str) -> None:
        """Deletes a conversation and its runs. If the server fails halfway, call it again.

        :raises ConversationBusy: if the conversation's latest turn hasn't finished
        """
        self._text("DELETE", f"/v1/conversations/{_quote(conversation_id)}")

    # Decisions

    def pending(self, run_id: str) -> list[dict]:
        """The calls the run waits for. Empty unless it is awaiting a decision."""
        return self._json("GET", f"/v1/runs/{_quote(run_id)}/decisions")["pending"]

    def decide(self, run_id: str, decisions: list[dict]) -> dict:
        """Resumes a paused run with decisions, such as
        ``{"callId": "3", "outcome": "approve"}``. The server records the authenticated user
        as the one who decided."""
        return self._json("POST", f"/v1/runs/{_quote(run_id)}/decisions",
                          {"decisions": decisions})

    def approve(self, run_id: str, call_id: str, reason: Optional[str] = None) -> dict:
        return self.decide(run_id, [_decision(call_id, "approve", reason)])

    def reject(self, run_id: str, call_id: str, reason: Optional[str] = None) -> dict:
        """Stops the call from running. The reason is sent to the model: "Rejected" if you
        give none."""
        return self.decide(run_id, [_decision(call_id, "reject", reason)])

    def replace_arguments(self, run_id: str, call_id: str, arguments: Any,
                          reason: Optional[str] = None) -> dict:
        decision = _decision(call_id, "replace_arguments", reason)
        decision["arguments"] = arguments
        return self.decide(run_id, [decision])

    # Records

    def record(self, run_id: str) -> dict:
        """The run record, in the format of ``spec/run-record.schema.json``."""
        return self._json("GET", f"/v1/runs/{_quote(run_id)}/record")

    def timeline(self, run_id: str) -> str:
        """The run as text, for people."""
        return self._text("GET", f"/v1/runs/{_quote(run_id)}/timeline")

    def run_graph(self, run_id: str, mermaid: bool = False) -> Any:
        """The run's calls and what caused them, or a Mermaid flowchart of them."""
        path = f"/v1/runs/{_quote(run_id)}/graph"
        return self._text("GET", path + "?format=mermaid") if mermaid else self._json("GET", path)

    # Events

    def events(self, run_id: str, after: Optional[str] = None, reconnect: bool = True,
               retries: int = 5) -> "Stream":
        """Streams the run's events until it stops running.

        :param after: the ID of the last event already received, to carry on after it
        :param reconnect: whether to reconnect after a dropped connection, from the last event
            received
        """
        return Stream(self, run_id, after, reconnect, retries)

    # HTTP

    def _request(self, method: str, path: str, body: Any = None,
                 headers: Optional[dict] = None) -> urllib.request.Request:
        data = None if body is None else json.dumps(body).encode()
        request = urllib.request.Request(self.base_url + path, data=data, method=method)
        if data is not None:
            request.add_header("Content-Type", "application/json")
        if self.token:
            request.add_header("Authorization", f"Bearer {self.token}")
        if _propagate is not None:
            # The current span's traceparent, so the server's run joins this trace.
            carrier: dict = {}
            _propagate.inject(carrier)
            for name, value in carrier.items():
                request.add_header(name, value)
        for name, value in (headers or {}).items():
            request.add_header(name, value)
        return request

    def _open(self, request: urllib.request.Request, timeout: float):
        try:
            return _OPENER.open(request, timeout=timeout)
        except urllib.error.HTTPError as e:
            body = e.read().decode("utf-8", "replace")
            try:
                error = json.loads(body)
                raise error_for(e.code, error.get("error", ""), error.get("message", ""),
                                error) from None
            except ValueError:
                raise LangbraidError(e.code, "http", body) from None

    def _text(self, method: str, path: str, body: Any = None,
              headers: Optional[dict] = None) -> str:
        with self._open(self._request(method, path, body, headers), self.timeout) as response:
            return response.read().decode("utf-8")

    def _json(self, method: str, path: str, body: Any = None,
              headers: Optional[dict] = None) -> Any:
        if method == "POST" and body is None:
            body = {}
        return json.loads(self._text(method, path, body, headers))


class Stream:
    """A run's events. Iterate over it; it ends when the run stops running.

    After it ends, ``run`` is the run's status from the server's ``end`` event, and ``texts``
    holds the text of each message. ``last_event_id`` is where to carry on later.
    """

    def __init__(self, client: Client, run_id: str, after: Optional[str], reconnect: bool,
                 retries: int):
        self._client = client
        self.run_id = run_id
        self.last_event_id = after
        self.run: Optional[dict] = None
        self.texts = Texts()
        self._reconnect = reconnect
        self._retries = retries
        self._response = None
        self._closed = False

    def __iter__(self) -> Iterator[Event]:
        failures = 0
        while not self._closed:
            try:
                for event in self._connect():
                    failures = 0
                    if event.type == "end":
                        self.run = event.data
                        self._close_response()
                        return
                    if event.id is not None:
                        self.last_event_id = event.id
                    self.texts.apply(event)
                    yield event
            except (OSError, urllib.error.URLError, ValueError):
                if self._closed:
                    return
            # The connection ended before the run did.
            self._close_response()
            failures += 1
            if not self._reconnect or failures > self._retries:
                raise ConnectionError(f"Lost the events of run {self.run_id}")
            time.sleep(min(0.1 * 2 ** failures, 5.0))

    def close(self) -> None:
        """Drops the connection. The run carries on."""
        self._closed = True
        self._close_response()

    def _connect(self) -> Iterator[Event]:
        headers = {"Accept": "text/event-stream"}
        if self.last_event_id is not None:
            headers["Last-Event-ID"] = self.last_event_id
        request = self._client._request("GET", f"/v1/runs/{_quote(self.run_id)}/events",
                                        headers=headers)
        self._response = self._client._open(request, self._client.stream_timeout)
        return parse(_lines(self._response))

    def _close_response(self) -> None:
        response, self._response = self._response, None
        if response is not None:
            try:
                response.close()
            except OSError:
                pass


def _lines(response) -> Iterator[str]:
    while True:
        line = response.readline()
        if not line:
            return
        yield line.decode("utf-8").rstrip("\r\n")


def _decision(call_id: str, outcome: str, reason: Optional[str]) -> dict:
    decision = {"callId": call_id, "outcome": outcome}
    if reason is not None:
        decision["reason"] = reason
    return decision


def _quote(run_id: str) -> str:
    return urllib.parse.quote(run_id, safe="")
