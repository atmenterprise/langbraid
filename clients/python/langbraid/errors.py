# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 Apps That Matter
"""Errors the server answers with."""

from typing import Optional


class LangbraidError(Exception):
    """A request the server refused or failed."""

    def __init__(self, status: int, code: str, message: str, details: Optional[dict] = None):
        super().__init__(f"{status} {code}: {message}")
        self.status = status
        self.code = code
        self.message = message
        self.details = details or {}


class Unauthenticated(LangbraidError):
    """401: the request wasn't authenticated."""


class Forbidden(LangbraidError):
    """403: the user may see the run, but not do this to it."""


class NotFound(LangbraidError):
    """404: no such run or conversation, or the user may not see it. The server doesn't say
    which."""


class Conflict(LangbraidError):
    """409: the run is not in a state that allows this, such as a decision made twice."""


class ConversationBusy(Conflict):
    """409: the conversation's latest turn hasn't finished.

    ``run_id`` is the run that has to finish first. Decide on it if it is ``paused``. Otherwise
    ``run_status`` says whether it is ``running``, or was ``interrupted`` and can be resumed.
    Cancelling it also lets the conversation go on.
    """

    @property
    def run_id(self) -> Optional[str]:
        return self.details.get("runId")

    @property
    def run_status(self) -> Optional[str]:
        return self.details.get("status")

    @property
    def paused(self) -> bool:
        return bool(self.details.get("paused"))


_BY_STATUS = {401: Unauthenticated, 403: Forbidden, 404: NotFound, 409: Conflict}


def error_for(status: int, code: str, message: str,
              details: Optional[dict] = None) -> LangbraidError:
    """:param details: the whole answer, which can have more fields"""
    if code == "conversation_busy":
        return ConversationBusy(status, code, message, details)
    return _BY_STATUS.get(status, LangbraidError)(status, code, message, details)
