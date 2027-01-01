// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.huggingface.internal;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.function.Consumer;
import uk.appsthatmatter.langbraid.core.model.ChatDelta;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.ModelException;

/** Sends chat requests to the Hugging Face router and reads its streamed answers. */
public final class RouterClient {

    private final HttpClient http;
    private final URI chatUri;
    private final String token;
    private final Settings settings;

    /** @param token the access token, or null to send none */
    public RouterClient(HttpClient http, URI baseUrl, String token, Settings settings) {
        this.http = http;
        String base = baseUrl.toString();
        this.chatUri = URI.create(
                (base.endsWith("/") ? base : base + "/") + "chat/completions");
        this.token = token;
        this.settings = settings;
    }

    public ChatResponse chat(ChatRequest request, Consumer<ChatDelta> onDelta)
            throws ModelException {
        if (!request.toolAdditions().isEmpty()) {
            throw new ModelException("Cannot send this request to Hugging Face: it doesn't support "
                    + "tools added during a conversation", false, null);
        }
        HttpRequest.Builder post = HttpRequest.newBuilder(chatUri)
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(RequestBody.of(settings, request)));
        if (token != null) {
            post.header("Authorization", "Bearer " + token);
        }
        try {
            HttpResponse<InputStream> response =
                    http.send(post.build(), HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream body = response.body()) {
                if (response.statusCode() != 200) {
                    throw httpError(response, body);
                }
                return new ResponseReader(settings.model(), ResponseReader.callNumber(request))
                        .read(body, onDelta);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw interrupted(e);
        } catch (IOException e) {
            // Reading a response body reports an interrupt as an IOException.
            if (Thread.currentThread().isInterrupted()) {
                throw interrupted(e);
            }
            throw new ModelException("Could not reach Hugging Face at " + chatUri, true, e);
        }
    }

    private static ModelException httpError(HttpResponse<?> response, InputStream body)
            throws IOException {
        int status = response.statusCode();
        String text = new String(body.readAllBytes(), StandardCharsets.UTF_8);
        boolean temporary = status == 408 || status == 429 || status >= 500;
        return new ModelException("Hugging Face returned " + status + ": "
                + ResponseReader.errorText(text), temporary,
                RetryAfter.of(response.headers(), Instant.now()), null);
    }

    private static ModelException interrupted(Exception cause) {
        return new ModelException("Interrupted while waiting for Hugging Face", false, cause);
    }
}
