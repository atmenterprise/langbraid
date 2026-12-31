// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test.replay;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.util.List;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.model.ChatDelta;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.ModelInfo;

/** Writes model calls as JSON, keeping the kind of each message part and delta. */
final class ModelJson {

    static final ObjectMapper MAPPER = JsonMapper.builder()
            .addMixIn(Part.class, PartTypes.class)
            .addMixIn(ChatDelta.class, DeltaTypes.class)
            .enable(SerializationFeature.INDENT_OUTPUT)
            .build();

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
    @JsonSubTypes({
        @JsonSubTypes.Type(value = Part.Text.class, name = "text"),
        @JsonSubTypes.Type(value = Part.Reasoning.class, name = "reasoning"),
        @JsonSubTypes.Type(value = Part.ToolCall.class, name = "tool_call"),
        @JsonSubTypes.Type(value = Part.ToolResult.class, name = "tool_result"),
        @JsonSubTypes.Type(value = Part.Opaque.class, name = "opaque")
    })
    private interface PartTypes {}

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
    @JsonSubTypes({
        @JsonSubTypes.Type(value = ChatDelta.Text.class, name = "text"),
        @JsonSubTypes.Type(value = ChatDelta.Reasoning.class, name = "reasoning")
    })
    private interface DeltaTypes {}

    /**
     * A whole recording.
     *
     * @param counts the token counts the model gave, or null in recordings from before 0.1.2
     */
    record Recording(ModelInfo model, List<Call> calls, List<Count> counts) {}

    /** How many input tokens the model said a request would use. */
    record Count(ChatRequest request, long tokens) {}

    /**
     * One call to the model.
     *
     * @param response the response, or null if the call failed
     * @param failure why it failed, or null
     */
    record Call(ChatRequest request, List<ChatDelta> deltas, ChatResponse response,
            Failure failure) {}

    /** Leaves out how long the provider asked to wait, so that a replay doesn't wait. */
    record Failure(String message, boolean retryable) {}

    private ModelJson() {}
}
