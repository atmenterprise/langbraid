// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.examples.approval;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.postgresql.ds.PGSimpleDataSource;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.agent.RunOptions;
import uk.appsthatmatter.langbraid.core.approval.Decision;
import uk.appsthatmatter.langbraid.core.approval.PendingDecision;
import uk.appsthatmatter.langbraid.core.event.RunEvent;
import uk.appsthatmatter.langbraid.core.journal.RunStore;
import uk.appsthatmatter.langbraid.core.model.ChatModel;
import uk.appsthatmatter.langbraid.core.record.RunTimeline;
import uk.appsthatmatter.langbraid.core.run.RunId;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.Tools;
import uk.appsthatmatter.langbraid.examples.support.Models;
import uk.appsthatmatter.langbraid.postgres.PostgresRunStore;

/**
 * An agent that must ask before it saves a note. The run pauses and is kept in PostgreSQL, so the
 * process can stop while it waits. Another process continues it with {@code --resume <run ID>}.
 *
 * <p>Set LANGBRAID_POSTGRES_URL to a JDBC URL, for example
 * {@code jdbc:postgresql://localhost:5432/postgres?user=postgres&password=secret}.
 */
public final class ApprovalExample {

    record Note(String title, String body) {}

    private static final Path NOTES =
            Path.of(System.getProperty("java.io.tmpdir"), "langbraid-notes");

    private ApprovalExample() {}

    public static void main(String[] args) throws IOException {
        List<String> rest = new ArrayList<>(List.of(args));
        RunId resume = null;
        int flag = rest.indexOf("--resume");
        if (flag >= 0) {
            resume = new RunId(rest.get(flag + 1));
            rest.subList(flag, flag + 2).clear();
        }
        Agent<String> writer = writer(Models.fromArgs(rest.toArray(String[]::new)), store());
        RunOptions options = RunOptions.defaults().withEvents(ApprovalExample::show);

        RunResult<String> result = resume == null
                ? writer.run("Write a short note on why archived files should be checked"
                        + " once a year, and save it.", options)
                : writer.resume(resume, List.of(), options);
        BufferedReader console =
                new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        while (result instanceof RunResult.AwaitingDecision<String> waiting) {
            System.out.printf("%nRun %s is waiting. You can stop this process now and continue"
                    + " later with --resume %s%n", waiting.run(), waiting.run());
            List<Decision> decisions = new ArrayList<>();
            for (PendingDecision pending : waiting.pending()) {
                decisions.add(ask(console, pending));
            }
            result = writer.resume(waiting.run(), decisions, options);
        }
        System.out.printf("%n%n%s%n", RunTimeline.render(writer.runRecord(result.run())));
    }

    static Agent<String> writer(ChatModel model, RunStore store) {
        Tool save = Tools.of("save_note", "Save a note.", Note.class, ToolEffect.IDEMPOTENT,
                (note, context) -> {
                    // The idempotency key names the file, so saving twice changes nothing.
                    String key = context.idempotencyKey().replaceAll("[^A-Za-z0-9-]", "-");
                    Files.createDirectories(NOTES);
                    Path file = NOTES.resolve(key + ".md");
                    Files.writeString(file, "# " + note.title() + "\n\n" + note.body() + "\n");
                    return "Saved as " + file;
                });
        return Agent.builder("writer")
                .model(model)
                .instructions("Write the note yourself, then save it with save_note."
                        + " Afterwards, reply with one sentence that says where it was saved.")
                .tools(save)
                .requireApproval("save_note")
                .store(store)
                .build();
    }

    private static PostgresRunStore store() {
        String url = System.getenv("LANGBRAID_POSTGRES_URL");
        if (url == null) {
            throw new IllegalStateException("Set LANGBRAID_POSTGRES_URL to a JDBC URL");
        }
        PGSimpleDataSource dataSource = new PGSimpleDataSource();
        dataSource.setUrl(url);
        PostgresRunStore store = new PostgresRunStore(dataSource);
        store.createTableIfMissing();
        return store;
    }

    private static Decision ask(BufferedReader console, PendingDecision pending)
            throws IOException {
        System.out.printf("%n%s wants to run %s with %s%n", pending.reason(), pending.toolName(),
                pending.argumentsJson());
        System.out.print("Approve? Type y, or a reason to reject: ");
        System.out.flush();
        String answer = console.readLine();
        if (answer == null) {
            throw new IllegalStateException("No answer, so the run stays paused");
        }
        String person = System.getProperty("user.name");
        return answer.strip().equalsIgnoreCase("y")
                ? pending.approve(person)
                : pending.reject(person, answer.strip());
    }

    private static void show(RunEvent event) {
        switch (event) {
            case RunEvent.RunStarted started ->
                    System.out.println(started.resumed() ? "[resumed]" : "[started]");
            case RunEvent.TextDelta text -> System.out.print(text.text());
            case RunEvent.AttemptDiscarded discarded ->
                    System.out.println(" [discarded, trying again]");
            case RunEvent.ToolStarted tool -> System.out.println("> " + tool.toolName());
            case RunEvent.ToolFinished tool -> System.out.println(
                    "< " + tool.toolName() + " " + tool.status().name().toLowerCase(Locale.ROOT));
            default -> { }
        }
    }
}
