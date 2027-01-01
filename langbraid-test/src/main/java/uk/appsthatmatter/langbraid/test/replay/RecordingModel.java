// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.test.replay;

import java.io.IOException;
import java.nio.file.Files;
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
 * Passes calls to a real model and keeps a copy of each, to replay later with
 * {@link ReplayModel}.
 *
 * <pre>{@code
 * RecordingModel recording = new RecordingModel(realModel);
 * agent(recording).call("...");
 * recording.save(Path.of("src/test/resources/runs/archiving.json"));
 * }</pre>
 */
public final class RecordingModel implements ChatModel {

    private final ChatModel model;
    private final List<ModelJson.Call> calls = new ArrayList<>();
    private final List<ModelJson.Count> counts = new ArrayList<>();

    public RecordingModel(ChatModel model) {
        this.model = model;
    }

    @Override
    public ModelInfo info() {
        return model.info();
    }

    @Override
    public ChatResponse chat(ChatRequest request, Consumer<ChatDelta> onDelta)
            throws ModelException {
        List<ChatDelta> deltas = new ArrayList<>();
        try {
            ChatResponse response = model.chat(request, delta -> {
                deltas.add(delta);
                onDelta.accept(delta);
            });
            add(new ModelJson.Call(request, deltas, response, null));
            return response;
        } catch (ModelException e) {
            add(new ModelJson.Call(request, deltas, null,
                    new ModelJson.Failure(e.getMessage(), e.retryable())));
            throw e;
        }
    }

    @Override
    public OptionalLong countTokens(ChatRequest request) throws ModelException {
        OptionalLong count = model.countTokens(request);
        if (count.isPresent()) {
            add(new ModelJson.Count(request, count.getAsLong()));
        }
        return count;
    }

    /** Writes every call so far to the file. */
    public synchronized void save(Path file) throws IOException {
        Files.createDirectories(file.toAbsolutePath().getParent());
        ModelJson.MAPPER.writeValue(
                file.toFile(), new ModelJson.Recording(model.info(), calls, counts));
    }

    private synchronized void add(ModelJson.Call call) {
        calls.add(call);
    }

    private synchronized void add(ModelJson.Count count) {
        counts.add(count);
    }
}
