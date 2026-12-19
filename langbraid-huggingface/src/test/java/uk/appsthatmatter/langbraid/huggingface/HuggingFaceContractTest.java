// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.huggingface;

import java.net.URI;
import uk.appsthatmatter.langbraid.core.model.ChatModel;
import uk.appsthatmatter.langbraid.test.contract.ChatModelContract;
import uk.appsthatmatter.langbraid.test.http.HttpCassette;

/**
 * Runs the shared contract against hand-written router streams, or the real router when
 * recording.
 */
class HuggingFaceContractTest extends ChatModelContract {

    @Override
    protected ChatModel model(URI baseUrl) {
        HuggingFaceModel.Builder model = HuggingFaceModel.builder("openai/gpt-oss-120b")
                .provider("cerebras")
                .baseUrl(baseUrl.resolve("/v1"));
        if (mode() != HttpCassette.Mode.RECORD) {
            model.token("test");
        }
        return model.build();
    }

    @Override
    protected URI upstream() {
        return URI.create("https://router.huggingface.co");
    }
}
