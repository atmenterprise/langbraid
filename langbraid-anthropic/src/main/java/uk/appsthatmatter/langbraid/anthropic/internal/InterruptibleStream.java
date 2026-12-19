// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.anthropic.internal;

import com.anthropic.client.AnthropicClient;
import com.anthropic.core.JsonValue;
import com.anthropic.core.http.StreamResponse;
import com.anthropic.helpers.MessageAccumulator;
import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.RawMessageStreamEvent;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.function.Consumer;
import uk.appsthatmatter.langbraid.core.model.ChatDelta;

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

        record Done(Streamed response) implements Item {}

        record Failed(RuntimeException failure) implements Item {}
    }

    private final BlockingQueue<Item> items = new LinkedBlockingQueue<>();
    private StreamResponse<RawMessageStreamEvent> open;
    private boolean abandoned;
    private JsonValue iterations;

    private InterruptibleStream() {}

    static Streamed run(AnthropicClient client, MessageCreateParams params,
            Consumer<ChatDelta> onDelta) throws InterruptedException {
        InterruptibleStream stream = new InterruptibleStream();
        Thread worker = Thread.ofVirtual().name("langbraid-anthropic")
                .start(() -> stream.read(client, params));
        try {
            return stream.deliver(onDelta);
        } catch (InterruptedException e) {
            stream.abandon();
            worker.interrupt();
            throw e;
        }
    }

    private Streamed deliver(Consumer<ChatDelta> onDelta) throws InterruptedException {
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

    private void read(AnthropicClient client, MessageCreateParams params) {
        MessageAccumulator accumulator = MessageAccumulator.create();
        try (StreamResponse<RawMessageStreamEvent> events =
                client.messages().createStreaming(params)) {
            if (!keepOpen(events)) {
                return;
            }
            events.stream().forEach(event -> {
                accumulator.accumulate(event);
                deltasIn(event);
                iterationsIn(event);
            });
            items.add(new Item.Done(new Streamed(complete(accumulator), iterations)));
        } catch (RuntimeException e) {
            items.add(new Item.Failed(e));
        }
    }

    private void deltasIn(RawMessageStreamEvent event) {
        event.contentBlockDelta().ifPresent(block -> {
            block.delta().text().ifPresent(
                    d -> items.add(new Item.Delta(new ChatDelta.Text(d.text()))));
            block.delta().thinking().ifPresent(
                    d -> items.add(new Item.Delta(new ChatDelta.Reasoning(d.thinking()))));
        });
    }

    private void iterationsIn(RawMessageStreamEvent event) {
        event.messageDelta().ifPresent(delta -> {
            JsonValue value = delta.usage()._additionalProperties().get("iterations");
            if (value != null) {
                iterations = value;
            }
        });
    }

    private static Message complete(MessageAccumulator accumulator) {
        try {
            return accumulator.message();
        } catch (IllegalStateException e) {
            throw new IncompleteStreamException(e);
        }
    }

    /** Returns false if the caller has already given up, after closing the stream. */
    private synchronized boolean keepOpen(StreamResponse<RawMessageStreamEvent> events) {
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
