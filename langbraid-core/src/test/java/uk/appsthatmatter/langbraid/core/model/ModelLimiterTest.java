// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Condition;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.run.Usage;

@Timeout(10)
class ModelLimiterTest {

    private static final Duration MINUTE = Duration.ofMinutes(1);
    private static final Consumer<ChatDelta> IGNORE = delta -> { };

    /** Waiting moves the clock instead of taking time. */
    private static final class FakeTime implements ModelLimiter.Time {

        private long now;

        @Override
        public long nanos() {
            return now;
        }

        @Override
        public void await(Condition changed, long nanos) throws InterruptedException {
            if (Thread.interrupted()) {
                throw new InterruptedException();
            }
            assertTrue(nanos < Long.MAX_VALUE, "it would wait for ever");
            now += nanos;
        }

        Duration elapsed() {
            return Duration.ofNanos(now);
        }
    }

    /** Fails with the prepared failures first, and then answers. */
    private static final class Model implements ChatModel {

        private final Deque<ModelException> failures = new ArrayDeque<>();
        private Usage usage = new Usage(1, 1);
        private int calls;

        @Override
        public ModelInfo info() {
            return new ModelInfo("test", "model", Set.of(), 1000L);
        }

        @Override
        public ChatResponse chat(ChatRequest request, Consumer<ChatDelta> onDelta)
                throws ModelException {
            calls++;
            if (!failures.isEmpty()) {
                throw failures.pop();
            }
            onDelta.accept(new ChatDelta.Text("Hi"));
            return new ChatResponse(
                    new Message(Message.Role.ASSISTANT, List.of(new Part.Text("Hi"))),
                    StopReason.COMPLETE, usage, "model");
        }

        @Override
        public OptionalLong countTokens(ChatRequest request) {
            return OptionalLong.of(42);
        }
    }

    private final FakeTime time = new FakeTime();
    private final Model model = new Model();

    /** A request of this many estimated input tokens. */
    private static ChatRequest request(int input, int maxOutput) {
        return new ChatRequest(
                "", List.of(Message.user("abcd".repeat(input))), List.of(), null, maxOutput);
    }

    private static ModelException busy(Duration retryAfter) {
        return new ModelException("busy", true, retryAfter, null);
    }

    @Test
    void waitsWhenThereAreTooManyRequestsInAPeriod() throws Exception {
        ChatModel limited = ModelLimiter.builder().requests(2, MINUTE).build(time).limit(model);
        limited.chat(request(1, 1), IGNORE);
        time.now += Duration.ofSeconds(20).toNanos();
        limited.chat(request(1, 1), IGNORE);
        assertEquals(Duration.ofSeconds(20), time.elapsed());
        limited.chat(request(1, 1), IGNORE);
        assertEquals(MINUTE, time.elapsed());
        limited.chat(request(1, 1), IGNORE);
        assertEquals(Duration.ofSeconds(80), time.elapsed());
    }

    @Test
    void replacesReservedTokensWithRealUsage() throws Exception {
        ChatModel limited = ModelLimiter.builder().tokens(100, MINUTE).build(time).limit(model);
        model.usage = new Usage(10, 5);
        limited.chat(request(10, 80), IGNORE);
        // The first call reserved 90 but used 15, so 85 more fit.
        limited.chat(request(5, 80), IGNORE);
        assertEquals(Duration.ZERO, time.elapsed());
        model.usage = new Usage(60, 30);
        limited.chat(request(10, 50), IGNORE);
        assertEquals(Duration.ZERO, time.elapsed());
        limited.chat(request(1, 1), IGNORE);
        assertEquals(MINUTE, time.elapsed());
    }

    @Test
    void aRequestLargerThanTheTokenLimitFailsAtOnce() throws Exception {
        ChatModel limited = ModelLimiter.builder().tokens(100, MINUTE).build(time).limit(model);
        ModelException e = assertThrows(ModelException.class,
                () -> limited.chat(request(101, 1), IGNORE));
        assertFalse(e.retryable());
        assertTrue(e.getMessage().contains("101") && e.getMessage().contains("100"),
                e::getMessage);
        assertEquals(0, model.calls);
        // A large output limit is only the most it could use, so it takes the whole limit.
        limited.chat(request(10, 16_000), IGNORE);
        assertEquals(Duration.ZERO, time.elapsed());
    }

    @Test
    void everyCallWaitsAfterTheProviderAskedForIt() throws Exception {
        ModelLimiter limiter = ModelLimiter.builder().build(time);
        Model other = new Model();
        model.failures.add(busy(Duration.ofSeconds(30)));
        ModelException e = assertThrows(ModelException.class,
                () -> limiter.limit(model).chat(request(1, 1), IGNORE));
        assertEquals("busy", e.getMessage());
        limiter.limit(other).chat(request(1, 1), IGNORE);
        assertEquals(Duration.ofSeconds(30), time.elapsed());
        limiter.limit(other).chat(request(1, 1), IGNORE);
        assertEquals(Duration.ofSeconds(30), time.elapsed());
    }

    @Test
    void givesUpAtOnceWhenTheWaitIsTooLong() throws Exception {
        ChatModel limited = ModelLimiter.builder().requests(1, MINUTE)
                .maxWait(Duration.ofSeconds(5)).build(time).limit(model);
        limited.chat(request(1, 1), IGNORE);
        ModelException e = assertThrows(ModelException.class,
                () -> limited.chat(request(1, 1), IGNORE));
        assertTrue(e.retryable());
        assertEquals(Optional.of(MINUTE), e.retryAfter());
        assertEquals(Duration.ZERO, time.elapsed());
        time.now += Duration.ofSeconds(56).toNanos();
        limited.chat(request(1, 1), IGNORE);
        assertEquals(MINUTE, time.elapsed());
    }

    @Test
    void aFallbackModelTakesOverWhenALimiterGivesUp() throws Exception {
        Model backup = new Model();
        FallbackModel fallback = new FallbackModel(List.of(
                ModelLimiter.builder().requests(1, MINUTE).maxWait(Duration.ZERO)
                        .build(time).limit(model),
                backup), time::nanos);
        for (int i = 0; i < 3; i++) {
            fallback.chat(request(1, 1), IGNORE);
        }
        assertEquals(1, model.calls);
        assertEquals(2, backup.calls);
        time.now += MINUTE.toNanos();
        fallback.chat(request(1, 1), IGNORE);
        assertEquals(2, model.calls);
    }

    @Test
    void aFallbackModelPassesOverAModelUntilItIsReady() throws Exception {
        Model backup = new Model();
        FallbackModel fallback = new FallbackModel(List.of(model, backup), time::nanos);
        model.failures.add(busy(MINUTE));
        fallback.chat(request(1, 1), IGNORE);
        fallback.chat(request(1, 1), IGNORE);
        assertEquals(1, model.calls);
        // The backup fails without asking for a wait, so it is still ready before the first.
        backup.failures.add(busy(null));
        ModelException e = assertThrows(ModelException.class,
                () -> fallback.chat(request(1, 1), IGNORE));
        assertEquals(Optional.empty(), e.retryAfter());
        backup.failures.add(busy(MINUTE.multipliedBy(2)));
        e = assertThrows(ModelException.class, () -> fallback.chat(request(1, 1), IGNORE));
        assertEquals(Optional.of(MINUTE), e.retryAfter());
        assertEquals(1, model.calls);
        time.now += MINUTE.toNanos();
        fallback.chat(request(1, 1), IGNORE);
        assertEquals(2, model.calls);
    }

    @Test
    void aFallbackModelTakesARequestThatIsTooLargeForTheFirst() throws Exception {
        Model backup = new Model();
        ChatModel small = ModelLimiter.builder().tokens(10, MINUTE).build(time).limit(model);
        FallbackModel fallback = new FallbackModel(List.of(small, backup), time::nanos);
        fallback.chat(request(11, 1), IGNORE);
        assertEquals(1, backup.calls);
        backup.failures.add(busy(null));
        assertTrue(assertThrows(ModelException.class,
                () -> fallback.chat(request(11, 1), IGNORE)).retryable());
        FallbackModel onlySmall = new FallbackModel(List.of(small, small), time::nanos);
        assertFalse(assertThrows(ModelException.class,
                () -> onlySmall.chat(request(11, 1), IGNORE)).retryable());
        assertEquals(0, model.calls);
    }

    @Test
    void anotherFailureDoesNotShortenTheWaitThatAProviderAskedFor() throws Exception {
        Model backup = new Model();
        FallbackModel[] fallback = new FallbackModel[1];
        // While this call is in progress, another one is told to wait.
        boolean[] nested = {false};
        ChatModel shared = new ChatModel() {
            @Override
            public ModelInfo info() {
                return model.info();
            }

            @Override
            public ChatResponse chat(ChatRequest request, Consumer<ChatDelta> onDelta)
                    throws ModelException {
                model.calls++;
                if (!nested[0]) {
                    nested[0] = true;
                    fallback[0].chat(request, IGNORE);
                    throw busy(null);
                }
                throw busy(MINUTE);
            }
        };
        fallback[0] = new FallbackModel(List.of(shared, backup), time::nanos);
        fallback[0].chat(request(1, 1), IGNORE);
        assertEquals(2, model.calls);
        fallback[0].chat(request(1, 1), IGNORE);
        assertEquals(2, model.calls);
    }

    @Test
    void aCallThatAnInnerLimiterRefusesCostsTheOuterNothing() throws Exception {
        ModelLimiter outer = ModelLimiter.builder()
                .requests(2, MINUTE).tokens(100, MINUTE).build(time);
        ChatModel both = outer.limit(ModelLimiter.builder().requests(1, MINUTE)
                .maxWait(Duration.ZERO).build(time).limit(model));
        both.chat(request(1, 1), IGNORE);
        for (int i = 0; i < 5; i++) {
            assertThrows(ModelException.class, () -> both.chat(request(50, 1), IGNORE));
        }
        outer.limit(new Model()).chat(request(50, 1), IGNORE);
        assertEquals(Duration.ZERO, time.elapsed());
    }

    @Test
    void aCallLongerThanThePeriodKeepsItsTokensUntilOnePeriodAfterItEnds() throws Exception {
        ModelLimiter limiter = ModelLimiter.builder()
                .tokens(100, MINUTE).maxWait(Duration.ZERO).build(time);
        ChatModel other = limiter.limit(new Model());
        model.usage = new Usage(10, 90);
        limiter.limit(model).chat(request(10, 90), delta -> {
            time.now += MINUTE.multipliedBy(2).toNanos();
            assertThrows(ModelException.class, () -> other.chat(request(1, 1), IGNORE));
        });
        ModelException e = assertThrows(ModelException.class,
                () -> other.chat(request(1, 1), IGNORE));
        assertEquals(Optional.of(MINUTE), e.retryAfter());
        time.now += MINUTE.toNanos();
        other.chat(request(1, 1), IGNORE);
    }

    @Test
    void releasesItsPlaceHoweverACallEnds() throws Exception {
        ChatModel limited = ModelLimiter.builder().maxConcurrentCalls(1).build(time).limit(model);
        model.failures.add(busy(null));
        assertThrows(ModelException.class, () -> limited.chat(request(1, 1), IGNORE));
        assertThrows(IllegalStateException.class, () -> limited.chat(request(1, 1), delta -> {
            throw new IllegalStateException("the listener failed");
        }));
        limited.chat(request(1, 1), IGNORE);
        assertEquals(3, model.calls);
    }

    @Test
    void anInterruptedWaitLeavesNothingBehind() throws Exception {
        ChatModel limited = ModelLimiter.builder().requests(1, MINUTE).build(time).limit(model);
        limited.chat(request(1, 1), IGNORE);
        Thread.currentThread().interrupt();
        ModelException e = assertThrows(ModelException.class,
                () -> limited.chat(request(1, 1), IGNORE));
        assertTrue(Thread.interrupted());
        assertFalse(e.retryable());
        limited.chat(request(1, 1), IGNORE);
        assertEquals(MINUTE, time.elapsed());
    }

    @Test
    void runsOnlySoManyCallsAtOnceForAllThreads() throws Exception {
        AtomicInteger running = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        CountDownLatch twoRunning = new CountDownLatch(2);
        ChatModel slow = new ChatModel() {
            @Override
            public ModelInfo info() {
                return model.info();
            }

            @Override
            public ChatResponse chat(ChatRequest request, Consumer<ChatDelta> onDelta) {
                most.accumulateAndGet(running.incrementAndGet(), Math::max);
                twoRunning.countDown();
                try {
                    twoRunning.await();
                    Thread.sleep(5);
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                running.decrementAndGet();
                return new ChatResponse(
                        Message.user("Hi"), StopReason.COMPLETE, Usage.NONE, "model");
            }
        };
        ModelLimiter limiter = ModelLimiter.builder().maxConcurrentCalls(2).build();
        AtomicInteger finished = new AtomicInteger();
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            ChatModel limited = limiter.limit(slow);
            threads.add(Thread.ofVirtual().start(() -> {
                try {
                    limited.chat(request(1, 1), IGNORE);
                    finished.incrementAndGet();
                } catch (ModelException e) {
                    throw new IllegalStateException(e);
                }
            }));
        }
        for (Thread thread : threads) {
            thread.join();
        }
        assertEquals(10, finished.get());
        assertEquals(2, most.get());
    }

    @Test
    void passesOnWhatTheModelSaysAboutItself() throws Exception {
        ChatModel limited = ModelLimiter.builder().requests(1, MINUTE).build(time).limit(model);
        assertEquals(model.info(), limited.info());
        assertEquals(OptionalLong.of(42), limited.countTokens(request(1, 1)));
        assertEquals(OptionalLong.of(42), limited.countTokens(request(1, 1)));
        List<ChatDelta> streamed = new ArrayList<>();
        assertSame(model.usage, limited.chat(request(1, 1), streamed::add).usage());
        assertEquals(List.of(new ChatDelta.Text("Hi")), streamed);
        assertEquals(Duration.ZERO, time.elapsed());
    }

    @Test
    void refusesModelsItCannotLimit() {
        ModelLimiter limiter = ModelLimiter.builder().build();
        assertThrows(IllegalArgumentException.class,
                () -> limiter.limit(FallbackModel.of(model)));
        ChatModel twice = ModelLimiter.builder().build().limit(limiter.limit(model));
        assertThrows(IllegalArgumentException.class, () -> limiter.limit(twice));
        assertThrows(IllegalArgumentException.class,
                () -> ModelLimiter.builder().requests(0, MINUTE));
        assertThrows(IllegalArgumentException.class,
                () -> ModelLimiter.builder().tokens(1, Duration.ZERO));
    }
}
