# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 Apps That Matter
"""Errors the server answers with."""


class LangbraidError(Exception):
    """A request the server refused or failed."""

    def __init__(self, status: int, code: str, message: str):
        super().__init__(f"{status} {code}: {message}")
        self.status = status
        self.code = code
        self.message = message


class Unauthenticated(LangbraidError):
    """401: the request wasn't authenticated."""


class Forbidden(LangbraidError):
    """403: the user may see the run, but not do this to it."""


class NotFound(LangbraidError):
    """404: no such run, or the user may not see it. The server doesn't say which."""


class Conflict(LangbraidError):
    """409: the run is not in a state that allows this, such as a decision made twice."""


_BY_STATUS = {401: Unauthenticated, 403: Forbidden, 404: NotFound, 409: Conflict}


def error_for(status: int, code: str, message: str) -> LangbraidError:
    return _BY_STATUS.get(status, LangbraidError)(status, code, message)
