// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.server.internal;

import com.fasterxml.jackson.databind.node.ObjectNode;

/** A request the server refuses, with the HTTP status and error code to answer with. */
public final class ApiException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final int status;
    private final String code;
    private final ObjectNode details;

    public ApiException(int status, String code, String message) {
        this(status, code, message, ServerJson.object());
    }

    /** @param details more fields of the answer */
    public ApiException(int status, String code, String message, ObjectNode details) {
        super(message);
        this.status = status;
        this.code = code;
        this.details = details;
    }

    public static ApiException notFound() {
        return new ApiException(404, "not_found", "Not found");
    }

    public static ApiException badRequest(String message) {
        return new ApiException(400, "bad_request", message);
    }

    public static ApiException forbidden() {
        return new ApiException(403, "forbidden", "Not allowed");
    }

    public static ApiException conflict(String message) {
        return new ApiException(409, "conflict", message);
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
    }

    public ObjectNode details() {
        return details;
    }
}
