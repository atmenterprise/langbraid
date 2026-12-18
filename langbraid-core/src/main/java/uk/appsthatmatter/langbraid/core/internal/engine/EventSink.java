// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import uk.appsthatmatter.langbraid.core.event.RunEvent;

/** Delivers events one at a time to the application, from a run and all the runs below it. */
final class EventSink {

    private static final Logger LOG = LoggerFactory.getLogger(EventSink.class);

    private final Consumer<RunEvent> consumer;
    private final ReentrantLock lock = new ReentrantLock();

    EventSink(Consumer<RunEvent> consumer) {
        this.consumer = consumer;
    }

    /**
     * Delivers the event, if there is one. It is created while holding the lock, so that sequence
     * numbers match the order of delivery.
     */
    void deliver(Supplier<Optional<RunEvent>> event) {
        lock.lock();
        try {
            event.get().ifPresent(consumer);
        } catch (RuntimeException e) {
            LOG.warn("An event consumer failed. The run continues.", e);
        } finally {
            lock.unlock();
        }
    }
}
