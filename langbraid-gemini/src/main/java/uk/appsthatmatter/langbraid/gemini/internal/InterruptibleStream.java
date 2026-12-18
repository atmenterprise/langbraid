// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.gemini.internal;

import com.google.genai.JsonSerializable;
import com.google.genai.ResponseStream;
import com.google.genai.types.GenerateContentResponse;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.function.Consumer;
import java.util.function.Supplier;
import uk.appsthatmatter.langbraid.core.model.ChatDelta;
import uk.appsthatmatter.langbraid.core.model.ChatResponse;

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

        record Failed(RuntimeException failure) implements Item {}
    }

    private final BlockingQueue<Item> items = new LinkedBlockingQueue<>();
    private ResponseStream<GenerateContentResponse> open;
    private boolean abandoned;

    private InterruptibleStream() {}

    /** @throws RuntimeException if the SDK fails or the response is incomplete */
    static ChatResponse run(Supplier<ResponseStream<GenerateContentResponse>> request,
            ResponseReader reader, Consumer<ChatDelta> onDelta) throws InterruptedException {
        InterruptibleStream stream = new InterruptibleStream();
        Thread worker = Thread.ofVirtual().name("langbraid-gemini")
                .start(() -> stream.read(request, reader));
        try {
            return stream.deliver(onDelta);
        } catch (InterruptedException e) {
            stream.abandon();
            worker.interrupt();
            throw e;
        }
    }

    private ChatResponse deliver(Consumer<ChatDelta> onDelta) throws InterruptedException {
        while (true) {
            switch (items.take()) {
                case Item.Delta delta -> onDelta.accept(delta.delta());
                case Item.Done done -> {
                    return done.response();
                }
                case Item.Failed failed -> throw failed.failure();
            }
        }
    }

    private void read(Supplier<ResponseStream<GenerateContentResponse>> request,
            ResponseReader reader) {
        try (ResponseStream<GenerateContentResponse> chunks = request.get()) {
            if (!keepOpen(chunks)) {
                return;
            }
            for (GenerateContentResponse chunk : chunks) {
                reader.accept(JsonSerializable.toJsonNode(chunk),
                        delta -> items.add(new Item.Delta(delta)));
            }
            items.add(new Item.Done(reader.response()));
        } catch (RuntimeException e) {
            items.add(new Item.Failed(e));
        }
    }

    /** Returns false if the caller has already given up, after closing the stream. */
    private synchronized boolean keepOpen(ResponseStream<GenerateContentResponse> chunks) {
        if (abandoned) {
            chunks.close();
            return false;
        }
        open = chunks;
        return true;
    }

    private synchronized void abandon() {
        abandoned = true;
        if (open != null) {
            open.close();
        }
    }
}
