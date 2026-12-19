// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.server;

/** A request the server refuses, with the HTTP status and error code to answer with. */
final class ApiException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final int status;
    private final String code;

    ApiException(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    static ApiException notFound() {
        return new ApiException(404, "not_found", "Not found");
    }

    static ApiException badRequest(String message) {
        return new ApiException(400, "bad_request", message);
    }

    static ApiException forbidden() {
        return new ApiException(403, "forbidden", "Not allowed");
    }

    static ApiException conflict(String message) {
        return new ApiException(409, "conflict", message);
    }

    int status() {
        return status;
    }

    String code() {
        return code;
    }
}
