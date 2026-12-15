package uk.appsthatmatter.langbraid.core.agent;

import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;
import uk.appsthatmatter.langbraid.core.event.RunEvent;
import uk.appsthatmatter.langbraid.core.run.Cancellation;

/**
 * Optional settings for one run.
 *
 * @param onEvent receives events one at a time. It can be called from different threads, and a
 *     slow consumer slows the run. If it throws, the error is logged and the run continues.
 * @param cancellation stops the run when it is cancelled
 */
public record RunOptions(Consumer<RunEvent> onEvent, Cancellation cancellation) {

    public RunOptions {
        Objects.requireNonNull(onEvent, "onEvent");
        Objects.requireNonNull(cancellation, "cancellation");
    }

    public static RunOptions defaults() {
        return new RunOptions(event -> { }, new Cancellation());
    }

    public RunOptions withEvents(Consumer<RunEvent> value) {
        return new RunOptions(value, cancellation);
    }

    public RunOptions withCancellation(Cancellation value) {
        return new RunOptions(onEvent, value);
    }
}
