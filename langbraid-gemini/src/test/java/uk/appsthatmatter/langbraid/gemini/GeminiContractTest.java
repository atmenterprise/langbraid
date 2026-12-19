// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.gemini;

import com.google.genai.Client;
import com.google.genai.types.HttpOptions;
import java.net.URI;
import uk.appsthatmatter.langbraid.core.model.ChatModel;
import uk.appsthatmatter.langbraid.test.contract.ChatModelContract;
import uk.appsthatmatter.langbraid.test.http.HttpCassette;

/** Runs the shared contract against hand-written Gemini streams, or the real API when recording. */
class GeminiContractTest extends ChatModelContract {

    @Override
    protected ChatModel model(URI baseUrl) {
        String key = mode() == HttpCassette.Mode.RECORD
                ? System.getenv().getOrDefault("GEMINI_API_KEY", System.getenv("GOOGLE_API_KEY"))
                : "test";
        Client client = Client.builder()
                .apiKey(key)
                .httpOptions(HttpOptions.builder().baseUrl(baseUrl.toString()).build())
                .build();
        return GeminiModel.builder("gemini-3-flash-preview")
                .client(client)
                .thinkingLevel(GeminiModel.ThinkingLevel.LOW)
                .build();
    }

    @Override
    protected URI upstream() {
        return URI.create("https://generativelanguage.googleapis.com");
    }
}
