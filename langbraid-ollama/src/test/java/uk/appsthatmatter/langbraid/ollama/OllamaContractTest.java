// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.ollama;

import java.net.URI;
import uk.appsthatmatter.langbraid.core.model.ChatModel;
import uk.appsthatmatter.langbraid.test.contract.ChatModelContract;

/** Runs the shared contract against recorded Ollama traffic, or a local Ollama when recording. */
class OllamaContractTest extends ChatModelContract {

    @Override
    protected ChatModel model(URI baseUrl) {
        return OllamaModel.builder("qwen3:1.7b")
                .baseUrl(baseUrl)
                .thinking(true)
                .temperature(0)
                .seed(1)
                .build();
    }

    @Override
    protected URI upstream() {
        return URI.create(System.getenv().getOrDefault("OLLAMA_URL", "http://localhost:11434"));
    }
}
