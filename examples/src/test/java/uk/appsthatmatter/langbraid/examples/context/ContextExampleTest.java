// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.examples.context;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import uk.appsthatmatter.langbraid.core.agent.Agent;
import uk.appsthatmatter.langbraid.core.content.FileContentStore;
import uk.appsthatmatter.langbraid.core.message.Message;
import uk.appsthatmatter.langbraid.core.message.Part;
import uk.appsthatmatter.langbraid.core.model.ChatRequest;
import uk.appsthatmatter.langbraid.core.retention.Retention;
import uk.appsthatmatter.langbraid.core.run.RunResult;
import uk.appsthatmatter.langbraid.test.ScriptedModel;

class ContextExampleTest {

    @TempDir
    Path directory;

    @Test
    void readsALogThatIsLargerThanTheBudgetAndDeletesIt() throws Exception {
        ScriptedModel model = LogReader.model();
        FileContentStore contents = new FileContentStore(directory);
        Agent<String> agent = ContextExample.operator(model, contents);

        RunResult<String> result = agent.run("Why did it fail?");

        RunResult.Completed<String> done = (RunResult.Completed<String>) result;
        assertEquals("The log says: checkout failed: the payment certificate has expired.",
                done.output());
        assertTrue(model.requests().stream().anyMatch(request -> request.tools().isEmpty()),
                "an older part was summarised");
        for (ChatRequest request : model.requests()) {
            assertTrue(request.estimatedInputTokens() < 5400, "every call stays in the budget");
            for (Message message : request.messages()) {
                for (Part part : message.parts()) {
                    assertTrue(!(part instanceof Part.ToolResult value)
                            || value.content().length() < 6000, "the log is sent in parts");
                }
            }
        }
        assertEquals(1, files());

        new Retention(agent.store()).withContent(contents).deleteRun(result.run());
        assertEquals(0, files());
    }

    @Test
    void runsToTheEnd() throws Exception {
        ContextExample.main(new String[0]);
    }

    private long files() throws Exception {
        try (Stream<Path> files = Files.walk(directory)) {
            return files.filter(Files::isRegularFile).count();
        }
    }
}
