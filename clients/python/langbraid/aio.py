# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 Apps That Matter
"""The client for asyncio. Each request runs on a worker thread, so nothing blocks the loop."""

from __future__ import annotations

import asyncio
from typing import Any, AsyncIterator, Optional

from .client import Client, Stream
from .sse import Event


class AsyncClient:
    """The same methods as :class:`Client`, as coroutines.

    >>> async with AsyncClient("http://127.0.0.1:8080", token="...") as client:
    ...     run = await client.start("orders", {...})
    ...     async for event in client.events(run["id"]):
    ...         print(event.type)
    """

    def __init__(self, base_url: str, token: Optional[str] = None, timeout: float = 30.0,
                 stream_timeout: float = 60.0, allow_insecure: bool = False):
        self.sync = Client(base_url, token, timeout, stream_timeout, allow_insecure)

    async def __aenter__(self) -> "AsyncClient":
        return self

    async def __aexit__(self, *exc) -> None:
        return None

    def __getattr__(self, name: str):
        method = getattr(self.sync, name)
        if not callable(method) or name.startswith("_") or name == "events":
            return method

        async def call(*args, **kwargs):
            return await asyncio.to_thread(method, *args, **kwargs)

        return call

    def events(self, run_id: str, after: Optional[str] = None, reconnect: bool = True,
               retries: int = 5) -> "AsyncStream":
        return AsyncStream(self.sync.events(run_id, after, reconnect, retries))


class AsyncStream:
    """A run's events, for ``async for``. Has the same attributes as :class:`Stream`."""

    def __init__(self, stream: Stream):
        self.stream = stream
        self._events = iter(stream)

    def __getattr__(self, name: str) -> Any:
        return getattr(self.stream, name)

    def __aiter__(self) -> AsyncIterator[Event]:
        return self

    async def __anext__(self) -> Event:
        event = await asyncio.to_thread(next, self._events, None)
        if event is None:
            raise StopAsyncIteration
        return event

    async def close(self) -> None:
        await asyncio.to_thread(self.stream.close)
