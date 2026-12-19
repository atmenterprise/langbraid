// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.run;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class CancellationTest {

    private final Cancellation cancellation = new Cancellation();
    private final AtomicInteger runs = new AtomicInteger();

    @Test
    void runsEachActionOnce() {
        cancellation.onCancel(runs::incrementAndGet);
        cancellation.cancel();
        cancellation.cancel();
        assertEquals(1, runs.get());
        assertTrue(cancellation.isCancelled());
    }

    @Test
    void runsAnActionImmediatelyIfAlreadyCancelled() {
        cancellation.cancel();
        cancellation.onCancel(runs::incrementAndGet);
        assertEquals(1, runs.get());
    }

    @Test
    void ignoresActionsThatWereRemoved() {
        cancellation.onCancel(runs::incrementAndGet).close();
        cancellation.cancel();
        assertEquals(0, runs.get());
    }

    @Test
    void oneFailingActionDoesNotStopTheOthers() {
        cancellation.onCancel(() -> {
            throw new IllegalStateException("broken");
        });
        cancellation.onCancel(runs::incrementAndGet);
        assertThrows(IllegalStateException.class, cancellation::cancel);
        assertEquals(1, runs.get());
    }
}
