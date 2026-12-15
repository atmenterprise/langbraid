package uk.appsthatmatter.langbraid.core.run;

/** Describes the run in progress. */
public interface RunContext {

    RunId runId();

    String agentName();

    /** Cancelled when the run must stop, whether by request or because of a limit. */
    Cancellation cancellation();
}
