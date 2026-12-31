// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.anthropic.internal;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.function.Supplier;

/**
 * Makes a call that isn't streamed on a separate thread, so that the calling thread can be
 * interrupted. Interrupting a virtual thread closes the connection it waits on, which ends the
 * call.
 */
final class InterruptibleCall {

    private InterruptibleCall() {}

    /** @throws RuntimeException if the SDK fails */
    static <T> T run(Supplier<T> call) throws InterruptedException {
        FutureTask<T> task = new FutureTask<>(call::get);
        Thread.ofVirtual().name("langbraid-anthropic").start(task);
        try {
            return task.get();
        } catch (InterruptedException e) {
            task.cancel(true);
            throw e;
        } catch (ExecutionException e) {
            switch (e.getCause()) {
                case RuntimeException failure -> throw failure;
                case Error failure -> throw failure;
                default -> throw new IllegalStateException(e.getCause());
            }
        }
    }
}
