// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.mcp.internal.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.server.access.RunAccess;
import uk.appsthatmatter.langbraid.server.access.RunContext;
import uk.appsthatmatter.langbraid.server.access.RunInfo;
import uk.appsthatmatter.langbraid.server.internal.ServerJson;
import uk.appsthatmatter.langbraid.server.internal.run.LiveRun;
import uk.appsthatmatter.langbraid.server.internal.run.Runs;
import uk.appsthatmatter.langbraid.server.internal.run.ServerLog;
import uk.appsthatmatter.langbraid.server.internal.run.Target;
import uk.appsthatmatter.langbraid.server.retention.ServerRetention;

/**
 * Runs what is offered with the run handling of {@code langbraid-server}, so that ownership,
 * idempotency keys, decisions and restarts work the same. The only class here that calls {@link Runs}.
 *
 * <p>A run goes on when the request that started it ends. Every method throws the server's
 * {@code ApiException} if it refuses.
 */
public final class ServedRuns {

    private final Runs runs;
    private final RunAccess access;
    private final long waitMillis;

    /** @param wait how long a call waits for a run to stop running */
    public ServedRuns(List<Offer> offers, RunAccess access, RunContext context, RunStore store,
            int maxRunning, Duration wait) {
        Map<String, Target> targets = new LinkedHashMap<>();
        offers.forEach(offer -> targets.put(offer.name(), offer.target()));
        this.runs = new Runs(targets, access, context, new ServerLog(store), maxRunning);
        this.access = access;
        this.waitMillis = wait.toMillis();
    }

    public ServerRetention retention() {
        return runs.retention();
    }

    boolean canStart(Caller caller, String target) {
        return access.canStart(caller.identity(), target);
    }

    boolean canDecide(Caller caller, JsonNode run) {
        String id = run.path("id").asText();
        RunInfo info = runs.visible(caller.identity(), id).info();
        return access.canDecide(caller.identity(), info);
    }

    /** Starts a run, or finds the one that the caller's key started, and returns its ID. */
    String start(Caller caller, String target, JsonNode input, String key) {
        ObjectNode body = ServerJson.object().put("target", target);
        body.set("input", input);
        return runs.start(caller.request(), caller.identity(), key, body).run().path("id").asText();
    }

    /** @param decisions as {@code POST /v1/runs/{runId}/decisions} takes them */
    void decide(Caller caller, String run, JsonNode decisions) {
        ObjectNode body = ServerJson.object();
        body.set("decisions", decisions);
        runs.decide(caller.request(), caller.identity(), run, body);
    }

    void resume(Caller caller, String run) {
        runs.resume(caller.request(), caller.identity(), run);
    }

    void cancel(Caller caller, String run) {
        runs.cancel(caller.request(), caller.identity(), run);
    }

    /** Waits a while for the run to stop running, and describes it. */
    ObjectNode await(Caller caller, String run) throws InterruptedException {
        ServerLog.Accepted accepted = runs.visible(caller.identity(), run);
        LiveRun live = runs.live(run);
        if (live != null) {
            live.awaitEnd(waitMillis);
        }
        return runs.describe(accepted);
    }

    ObjectNode describe(Caller caller, String run) {
        return runs.describe(runs.visible(caller.identity(), run));
    }
}
