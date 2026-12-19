// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test.http;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * The contents of a cassette file: recorded requests and the responses to them.
 *
 * @param source "recorded" for real traffic, or "hand-written"
 */
record Cassette(String source, List<Exchange> exchanges) {

    static final String RECORDED = "recorded";

    Cassette {
        exchanges = new ArrayList<>(exchanges);
    }

    /** One request and its response. The request is null until a hand-written one is filled. */
    record Exchange(Request request, Response response) {}

    /** @param body the JSON body, or null if there was none */
    record Request(String method, String path, JsonNode body) {}

    /** The body is kept as lines, so that cassettes are easy to read and compare. */
    record Response(int status, String contentType, List<String> body) {

        static Response of(int status, String contentType, String body) {
            return new Response(status, contentType, List.of(body.split("\n", -1)));
        }

        byte[] bytes() {
            return String.join("\n", body).getBytes(StandardCharsets.UTF_8);
        }
    }
}
