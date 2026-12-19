// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.openai;

import com.openai.client.okhttp.OpenAIOkHttpClient;
import java.net.URI;
import uk.appsthatmatter.langbraid.core.model.ChatModel;
import uk.appsthatmatter.langbraid.test.contract.ChatModelContract;
import uk.appsthatmatter.langbraid.test.http.HttpCassette;

/** Runs the shared contract against hand-written OpenAI streams, or the real API when recording. */
class OpenAiContractTest extends ChatModelContract {

    @Override
    protected ChatModel model(URI baseUrl) {
        OpenAIOkHttpClient.Builder client = OpenAIOkHttpClient.builder();
        if (mode() == HttpCassette.Mode.RECORD) {
            client.fromEnv();
        } else {
            client.apiKey("test");
        }
        return OpenAiModel.builder("gpt-5.2")
                .client(client.baseUrl(baseUrl.resolve("/v1").toString()).build())
                .effort(OpenAiModel.Effort.LOW)
                .build();
    }

    @Override
    protected URI upstream() {
        return URI.create("https://api.openai.com");
    }
}
