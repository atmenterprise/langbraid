package uk.appsthatmatter.langbraid.core.run;

/** How a run ended. Failures are thrown as {@link AgentException} instead. */
public sealed interface RunResult<T> {

    RunId run();

    Usage usage();

    record Completed<T>(RunId run, T output, Usage usage) implements RunResult<T> {}

    record LimitReached<T>(RunId run, Limit limit, Usage usage) implements RunResult<T> {}

    record Cancelled<T>(RunId run, Usage usage) implements RunResult<T> {}
}
