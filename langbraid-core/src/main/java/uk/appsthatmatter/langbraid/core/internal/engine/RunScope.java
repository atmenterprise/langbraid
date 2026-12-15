package uk.appsthatmatter.langbraid.core.internal.engine;

import java.util.concurrent.atomic.AtomicInteger;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.run.Cancellation;
import uk.appsthatmatter.langbraid.core.run.RunContext;
import uk.appsthatmatter.langbraid.core.run.RunId;

/** Everything that belongs to one run in progress. */
final class RunScope implements RunContext {

    private final RunId id = RunId.random();
    private final String agentName;
    private final CallScope caller;
    private final RunControl control;
    private final RunJournal journal;
    private final RunEvents events;
    private final AtomicInteger calls = new AtomicInteger();

    private RunScope(
            String agentName,
            CallScope caller,
            RunControl control,
            RunStore store,
            EventSink sink) {
        this.agentName = agentName;
        this.caller = caller;
        this.control = control;
        this.journal = new RunJournal(store, id);
        this.events = new RunEvents(sink, id, caller == null ? null : caller.callId());
    }

    static RunScope root(
            String agentName, RunControl control, RunStore store, EventSink sink) {
        return new RunScope(agentName, null, control, store, sink);
    }

    /** A run started by a tool call. It shares the calling run's store and event stream. */
    static RunScope nested(String agentName, RunControl control, CallScope caller) {
        return new RunScope(agentName, caller, control,
                caller.run().journal.store(), caller.run().events.sink());
    }

    @Override
    public RunId runId() {
        return id;
    }

    @Override
    public String agentName() {
        return agentName;
    }

    @Override
    public Cancellation cancellation() {
        return control.cancellation();
    }

    /** The tool call that started this run, or null. */
    CallScope caller() {
        return caller;
    }

    RunControl control() {
        return control;
    }

    RunJournal journal() {
        return journal;
    }

    RunEvents events() {
        return events;
    }

    CallScope newCall() {
        return new CallScope(this, id + "/" + calls.incrementAndGet());
    }
}
