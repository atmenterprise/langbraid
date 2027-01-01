// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.ollama.internal;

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

/** Sends chat requests to Ollama and reads its streamed answers. */
public final class OllamaClient {

    private final HttpClient http;
    private final URI chatUri;
    private final OllamaSettings settings;

    public OllamaClient(HttpClient http, URI baseUrl, OllamaSettings settings) {
        this.http = http;
        this.chatUri = baseUrl.resolve("/api/chat");
        this.settings = settings;
    }

    public ChatResponse chat(ChatRequest request, Consumer<ChatDelta> onDelta)
            throws ModelException {
        if (!request.toolAdditions().isEmpty()) {
            throw new ModelException("Cannot send this request to Ollama: it doesn't support "
                    + "tools added during a conversation", false, null);
        }
        HttpRequest post = HttpRequest.newBuilder(chatUri)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(RequestBody.of(settings, request)))
                .build();
        try {
            HttpResponse<InputStream> response =
                    http.send(post, HttpResponse.BodyHandlers.ofInputStream());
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
            throw new ModelException("Could not reach Ollama at " + chatUri, true, e);
        }
    }

    private static ModelException httpError(HttpResponse<?> response, InputStream body)
            throws IOException {
        int status = response.statusCode();
        String text = new String(body.readAllBytes(), StandardCharsets.UTF_8);
        boolean temporary = status == 408 || status == 429 || status >= 500;
        return new ModelException(
                "Ollama returned " + status + ": " + ResponseReader.errorText(text), temporary,
                RetryAfter.of(response.headers(), Instant.now()), null);
    }

    private static ModelException interrupted(Exception cause) {
        return new ModelException("Interrupted while waiting for Ollama", false, cause);
    }
}
