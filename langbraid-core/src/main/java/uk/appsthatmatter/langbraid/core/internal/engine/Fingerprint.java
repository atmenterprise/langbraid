// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.internal.engine;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import uk.appsthatmatter.langbraid.core.internal.json.Json;
import uk.appsthatmatter.langbraid.core.skill.Skill;
import uk.appsthatmatter.langbraid.core.tool.ToolSpec;

/** Identifies an agent's instructions, tools and output, to detect changes between runs. */
final class Fingerprint {

    private Fingerprint() {}

    static String of(String instructions, List<ToolSpec> tools, String outputSchemaJson) {
        return of(Arrays.asList(instructions, tools, outputSchemaJson));
    }

    /**
     * Identifies an agent. Without skills the result is the same as before there were any.
     *
     * @param skills the agent's skills, whose content it can learn during a run
     */
    static String of(String instructions, List<ToolSpec> tools, String outputSchemaJson,
            List<Skill> skills) {
        return skills.isEmpty()
                ? of(instructions, tools, outputSchemaJson)
                : of(Arrays.asList(instructions, tools, outputSchemaJson,
                        skills.stream().map(Skill::contentHash).toList()));
    }

    /**
     * Identifies an agent with a tool selector.
     *
     * @param tools the tools that are always offered
     * @param selectable the others, because a run can use any of them
     */
    static String of(String instructions, List<ToolSpec> tools, String outputSchemaJson,
            List<Skill> skills, List<ToolSpec> selectable) {
        return of(Arrays.asList(instructions, tools, outputSchemaJson,
                skills.stream().map(Skill::contentHash).toList(), selectable));
    }

    /** Identifies anything that can be written as JSON. */
    static String of(Object definition) {
        String content = Json.write(definition);
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(content.getBytes(StandardCharsets.UTF_8));
            return "sha256:" + HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Every Java platform has SHA-256", e);
        }
    }
}
