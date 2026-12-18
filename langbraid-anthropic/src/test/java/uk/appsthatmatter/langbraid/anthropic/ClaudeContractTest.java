// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.anthropic;

import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import java.net.URI;
import uk.appsthatmatter.langbraid.core.model.ChatModel;
import uk.appsthatmatter.langbraid.test.contract.ChatModelContract;
import uk.appsthatmatter.langbraid.test.http.HttpCassette;

/** Runs the shared contract against hand-written Claude streams, or the real API when recording. */
class ClaudeContractTest extends ChatModelContract {

    @Override
    protected ChatModel model(URI baseUrl) {
        AnthropicOkHttpClient.Builder client = AnthropicOkHttpClient.builder();
        if (mode() == HttpCassette.Mode.RECORD) {
            client.fromEnv();
        } else {
            client.apiKey("test");
        }
        return ClaudeModel.builder("claude-opus-5-5")
                .client(client.baseUrl(baseUrl.toString()).build())
                .build();
    }

    @Override
    protected URI upstream() {
        return URI.create("https://api.anthropic.com");
    }
}
