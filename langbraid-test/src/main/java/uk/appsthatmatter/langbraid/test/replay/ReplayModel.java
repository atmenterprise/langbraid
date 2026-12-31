// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test.replay;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;
import java.util.function.Consumer;
import uk.appsthatmatter.langbraid.core.model.ChatDelta;
import uk.appsthatmatter.langbraid.core.model.ChatModel;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.ModelException;
import uk.appsthatmatter.langbraid.core.model.ModelInfo;

/**
 * Answers from a {@link RecordingModel} file. Each request must equal one that was recorded,
 * so a change to an agent's instructions, tools or conversation is noticed.
 *
 * <p>Calls may arrive in a different order from the recording, as they can when tools run at
 * the same time. Each recorded call is used once.
 */
public final class ReplayModel implements ChatModel {

    private final ModelInfo info;
    private final List<ModelJson.Call> unused;
    private final List<ModelJson.Count> counts;

    private ReplayModel(ModelJson.Recording recording) {
        this.info = recording.model();
        this.unused = new ArrayList<>(recording.calls());
        this.counts = recording.counts() == null ? List.of() : List.copyOf(recording.counts());
    }

    public static ReplayModel from(Path file) throws IOException {
        return new ReplayModel(ModelJson.MAPPER.readValue(file.toFile(), ModelJson.Recording.class));
    }

    @Override
    public ModelInfo info() {
        return info;
    }

    /** @throws IllegalStateException if no unused recorded call has this request */
    @Override
    public ChatResponse chat(ChatRequest request, Consumer<ChatDelta> onDelta)
            throws ModelException {
        ModelJson.Call call = take(request);
        call.deltas().forEach(onDelta);
        if (call.failure() != null) {
            throw new ModelException(call.failure().message(), call.failure().retryable(), null);
        }
        return call.response();
    }

    /** The recorded count for this request, or empty if none was recorded. */
    @Override
    public OptionalLong countTokens(ChatRequest request) {
        return counts.stream()
                .filter(count -> count.request().equals(request))
                .mapToLong(ModelJson.Count::tokens)
                .findFirst();
    }

    /** Whether every recorded call has been used. */
    public synchronized boolean isFinished() {
        return unused.isEmpty();
    }

    private synchronized ModelJson.Call take(ChatRequest request) {
        for (int i = 0; i < unused.size(); i++) {
            if (unused.get(i).request().equals(request)) {
                return unused.remove(i);
            }
        }
        throw new IllegalStateException("No recorded call has this request: " + request);
    }
}
