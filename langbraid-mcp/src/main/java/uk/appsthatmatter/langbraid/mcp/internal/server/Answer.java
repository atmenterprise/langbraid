// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.mcp.internal.server;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * An answer to an HTTP request.
 *
 * @param body a JSON-RPC message, or null for none
 */
record Answer(int status, Object body) {

    static final int INVALID_REQUEST = -32600;
    static final int INVALID_PARAMS = -32602;

    /** @param id the ID of the JSON-RPC request, or null if there is none to answer */
    static Answer error(int status, Object id, int code, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("jsonrpc", "2.0");
        body.put("id", id);
        body.put("error", Map.of("code", code, "message", message));
        return new Answer(status, body);
    }
}
