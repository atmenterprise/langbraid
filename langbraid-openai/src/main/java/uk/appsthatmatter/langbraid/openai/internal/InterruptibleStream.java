// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.openai.internal;

import com.fasterxml.jackson.databind.JsonNode;
import com.openai.core.ObjectMappers;
import com.openai.core.http.StreamResponse;
import com.openai.models.responses.ResponseStreamEvent;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.function.Consumer;
import java.util.function.Supplier;
import uk.appsthatmatter.langbraid.core.model.ChatDelta;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;
import uk.appsthatmatter.langbraid.core.model.ModelException;

/**
 * Streams a response on a separate thread, so that the calling thread can be interrupted.
 *
 * <p>The SDK's HTTP client does not respond to interrupts while it waits for data. The caller
 * instead waits on a queue, which does, and closes the stream when it is interrupted. Deltas
 * are still delivered on the calling thread.
 */
final class InterruptibleStream {

    /** What the streaming thread passes to the caller. */
    private sealed interface Item {
        record Delta(ChatDelta delta) implements Item {}

        record Done(ChatResponse response) implements Item {}

        record Failed(Exception failure) implements Item {}
    }

    private final BlockingQueue<Item> items = new LinkedBlockingQueue<>();
    private StreamResponse<ResponseStreamEvent> open;
    private boolean abandoned;

    private InterruptibleStream() {}

    /**
     * @throws ModelException if the reader rejects the response
     * @throws RuntimeException if the SDK fails
     */
    static ChatResponse run(Supplier<StreamResponse<ResponseStreamEvent>> request,
            ResponseReader reader, Consumer<ChatDelta> onDelta)
            throws InterruptedException, ModelException {
        InterruptibleStream stream = new InterruptibleStream();
        Thread worker = Thread.ofVirtual().name("langbraid-openai")
                .start(() -> stream.read(request, reader));
        try {
            return stream.deliver(onDelta);
        } catch (InterruptedException e) {
            stream.abandon();
            worker.interrupt();
            throw e;
        }
    }

    private ChatResponse deliver(Consumer<ChatDelta> onDelta)
            throws InterruptedException, ModelException {
        while (true) {
            switch (items.take()) {
                case Item.Delta delta -> onDelta.accept(delta.delta());
                case Item.Done done -> {
                    return done.response();
                }
                case Item.Failed failed -> {
                    if (failed.failure() instanceof ModelException e) {
                        throw e;
                    }
                    throw (RuntimeException) failed.failure();
                }
            }
        }
    }

    private void read(Supplier<StreamResponse<ResponseStreamEvent>> request,
            ResponseReader reader) {
        try (StreamResponse<ResponseStreamEvent> events = request.get()) {
            if (!keepOpen(events)) {
                return;
            }
            var iterator = events.stream().iterator();
            while (iterator.hasNext()) {
                JsonNode event = ObjectMappers.jsonMapper().valueToTree(iterator.next());
                reader.accept(event, delta -> items.add(new Item.Delta(delta)));
                if (reader.finished()) {
                    break;
                }
            }
            items.add(new Item.Done(reader.response()));
        } catch (ModelException | RuntimeException e) {
            items.add(new Item.Failed(e));
        }
    }

    /** Returns false if the caller has already given up, after closing the stream. */
    private synchronized boolean keepOpen(StreamResponse<ResponseStreamEvent> events) {
        if (abandoned) {
            events.close();
            return false;
        }
        open = events;
        return true;
    }

    private synchronized void abandon() {
        abandoned = true;
        if (open != null) {
            open.close();
        }
    }
}
