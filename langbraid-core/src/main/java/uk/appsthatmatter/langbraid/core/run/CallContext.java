package uk.appsthatmatter.langbraid.core.run;

/** Describes one model or tool call within a run. */
public interface CallContext extends RunContext {

    /** Unique across runs, and the same in events and in the run record. */
    String callId();
}
