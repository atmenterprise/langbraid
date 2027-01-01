# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 Apps That Matter
"""The client against a fake server: reconnecting, retried starts and errors."""

import asyncio
import json
import pathlib
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from langbraid import (
    AsyncClient, Client, Conflict, ConversationBusy, LangbraidError, NotFound,
)

STREAMS = pathlib.Path(__file__).resolve().parents[3] / "spec" / "streams"
RUN = "5f0c1d2e-3a4b-4c5d-8e6f-7a8b9c0d1e2f"
REST = (
    'id: 10\nevent: tool_finished\ndata: {"id":"10","runId":"r","operationId":"4",'
    '"type":"tool_finished","tool":"lookup","status":"succeeded"}\n\n'
    'event: end\ndata: {"id":"' + RUN + '","target":"orders","status":"completed"}\n\n')


class FakeServer(BaseHTTPRequestHandler):
    seen = []
    keys = []
    bodies = []
    fail_starts = 0

    def log_message(self, *args):
        pass

    def do_GET(self):
        FakeServer.seen.append((self.path, self.headers.get("Last-Event-ID"),
                                self.headers.get("Authorization")))
        if self.path == "/redirect":
            self.send_response(302)
            self.send_header("Location", "http://elsewhere.example/steal")
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        if self.path == f"/v1/runs/{RUN}/events":
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream")
            self.end_headers()
            if self.headers.get("Last-Event-ID") is None:
                self.wfile.write((STREAMS / "interrupted.sse").read_bytes())
            else:
                self.wfile.write(REST.encode())
            self.wfile.flush()
            self.close_connection = True
        elif self.path == "/v1/conversations/chat-1":
            self._json(200, {"id": "chat-1", "turns": []})
        else:
            self._json(404, {"error": "not_found", "message": "Not found"})

    def do_DELETE(self):
        FakeServer.seen.append((self.path, None, self.headers.get("Authorization")))
        if self.path == "/v1/conversations/chat-1":
            self.send_response(204)
            self.end_headers()
        else:
            self._json(404, {"error": "not_found", "message": "Not found"})

    def do_POST(self):
        length = int(self.headers.get("Content-Length", 0))
        body = json.loads(self.rfile.read(length) or b"{}")
        if self.path == "/v1/runs":
            FakeServer.keys.append(self.headers.get("Idempotency-Key"))
            FakeServer.bodies.append(body)
            if body.get("conversation") == "busy":
                self._json(409, {"error": "conversation_busy", "message": "not finished",
                                 "runId": RUN, "status": "awaiting_decision", "paused": True})
                return
            if FakeServer.fail_starts > 0:
                FakeServer.fail_starts -= 1
                self.close_connection = True
                self.connection.close()  # the answer is lost
                return
            self._json(201, {"id": RUN, "target": body["target"], "status": "running"})
        elif self.path.endswith("/decisions"):
            self._json(409, {"error": "conflict", "message": "not waiting"})
        else:
            self._json(404, {"error": "not_found", "message": "Not found"})

    def _json(self, status, value):
        data = json.dumps(value).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)


class ClientTest(unittest.TestCase):

    @classmethod
    def setUpClass(cls):
        cls.server = ThreadingHTTPServer(("127.0.0.1", 0), FakeServer)
        threading.Thread(target=cls.server.serve_forever, daemon=True).start()
        cls.url = f"http://127.0.0.1:{cls.server.server_address[1]}"

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()

    def setUp(self):
        FakeServer.seen.clear()
        FakeServer.keys.clear()
        FakeServer.bodies.clear()

    def test_reconnects_after_the_last_complete_event(self):
        stream = Client(self.url, token="t").events(RUN)

        events = [(e.id, e.type) for e in stream]

        self.assertEqual([("9", "tool_started"), ("10", "tool_finished")], events)
        self.assertEqual([None, "9"], [last for _, last, _ in FakeServer.seen])
        self.assertEqual("Bearer t", FakeServer.seen[0][2])
        self.assertEqual("completed", stream.run["status"])
        self.assertEqual("10", stream.last_event_id)

    def test_does_not_reconnect_when_asked_not_to(self):
        with self.assertRaises(ConnectionError):
            list(Client(self.url).events(RUN, reconnect=False))

    def test_retries_a_start_with_the_same_key(self):
        FakeServer.fail_starts = 1

        run = Client(self.url).start("orders", {"item": "tea"})

        self.assertEqual(RUN, run["id"])
        self.assertEqual(2, len(FakeServer.keys))
        self.assertEqual(FakeServer.keys[0], FakeServer.keys[1])

    def test_sends_a_conversation_only_when_asked(self):
        client = Client(self.url)

        client.start("support", "Hello")
        client.start("support", "Hello", conversation="chat-1")

        self.assertEqual([{"target": "support", "input": "Hello"},
                          {"target": "support", "input": "Hello", "conversation": "chat-1"}],
                         FakeServer.bodies)

    def test_reads_and_deletes_conversations(self):
        client = Client(self.url, token="t")

        self.assertEqual([], client.conversation("chat-1")["turns"])
        self.assertIsNone(client.delete_conversation("chat-1"))
        with self.assertRaises(NotFound):
            client.conversation("a/b")
        with self.assertRaises(NotFound):
            client.delete_conversation("other")

        self.assertEqual(["/v1/conversations/chat-1", "/v1/conversations/chat-1",
                          "/v1/conversations/a%2Fb", "/v1/conversations/other"],
                         [path for path, _, _ in FakeServer.seen])

    def test_says_which_run_holds_a_conversation_up(self):
        with self.assertRaises(Conflict) as raised:
            Client(self.url).start("support", "Hello", conversation="busy")
        self.assertIsInstance(raised.exception, ConversationBusy)
        self.assertEqual(RUN, raised.exception.run_id)
        self.assertEqual("awaiting_decision", raised.exception.run_status)
        self.assertTrue(raised.exception.paused)
        self.assertEqual(409, raised.exception.status)

    def test_turns_errors_into_exceptions(self):
        client = Client(self.url)
        with self.assertRaises(NotFound):
            client.get("missing")
        with self.assertRaises(Conflict) as raised:
            client.approve(RUN, "3")
        self.assertEqual("conflict", raised.exception.code)

    def test_never_follows_a_redirect_with_the_token(self):
        client = Client(self.url, token="secret")
        with self.assertRaises(LangbraidError) as raised:
            client._json("GET", "/redirect")
        self.assertEqual(302, raised.exception.status)

    def test_refuses_to_send_a_token_unencrypted(self):
        with self.assertRaises(ValueError):
            Client("http://agents.example.com", token="secret")
        Client("http://agents.example.com", token="secret", allow_insecure=True)
        Client("https://agents.example.com", token="secret")
        Client("http://agents.example.com")

    def test_async_client(self):
        async def follow():
            client = AsyncClient(self.url)
            started = await client.start("orders", {"item": "tea"})
            stream = client.events(started["id"])
            types = [event.type async for event in stream]
            return types, stream.run

        types, run = asyncio.run(follow())

        self.assertEqual(["tool_started", "tool_finished"], types)
        self.assertEqual("completed", run["status"])


if __name__ == "__main__":
    unittest.main()
