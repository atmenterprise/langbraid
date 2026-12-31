// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.skill;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class FrontMatterTest {

    @Test
    void readsPlainText() {
        assertEquals("Handles refunds, see http://x.test/a:b",
                description("description: Handles refunds, see http://x.test/a:b"));
        assertEquals("It's \"quoted\" inside", description("description: It's \"quoted\" inside"));
        assertEquals("text", description("description:   text  # a comment"));
        assertEquals("a#b", description("description: a#b"));
        assertEquals("-dash", description("description: -dash"));
        assertEquals("42", description("description: 42"));
        assertEquals("tab", description("description:\ttab"));
    }

    @Test
    void joinsPlainTextOverSeveralLines() {
        assertEquals("one two\nthree", description("description: one\n  two\n\n  three\n\nx: y"));
        assertEquals("one \"two\"", description("description:\n  one\n  \"two\""));
        assertEquals("one", description("description: # comment\n  one"));
    }

    @Test
    void readsQuotedText() {
        assertEquals("a: b # c", description("description: \"a: b # c\""));
        assertEquals("a \"b\" \\ / \n \t \u00e9",
                description("description: \"a \\\"b\\\" \\\\ \\/ \\n \\t \\u00e9\""));
        assertEquals("it's \\n", description("description: 'it''s \\n' # comment"));
        assertEquals("", description("description: \"\""));
        assertEquals("null", description("description: 'null'"));
    }

    @Test
    void readsBlocks() {
        assertEquals("one\n  two\n\n# three: x",
                description("description: |\n  one\n    two\n\n  # three: x\n\nlicense: MIT"));
        assertEquals("one two\nthree", description("description: >\n  one\n  two\n\n  three\n"));
        assertEquals("one\n  - two\nthree four",
                description("description: >- # comment\n  one\n    - two\n  three\n  four"));
        assertEquals("one\n\n  two", description("description: >\n one\n\n   two"));
        assertEquals("a", description("description: |+\n  a\n\n\n"));
    }

    @Test
    void ignoresOtherKeysWhateverTheyHold() {
        assertEquals("yes", description("""
                Display Name: no
                cl\u00e9: no
                license: "Apache
                  description: no
                metadata:
                  description: no
                  list: [a, {b: c}]
                allowed-tools:
                - Bash(git:*)
                - Read

                # comment
                - More
                notes: |
                  name: no
                description: yes"""));
    }

    @Test
    void readsNullAsMissing() {
        for (String value : new String[] {"", " ", " ~", " null", " # comment"}) {
            assertNull(description("description:" + value), value);
        }
        assertNull(description("license: MIT"));
    }

    @Test
    void separatesTheBody() {
        FrontMatter content = FrontMatter.parse("s/SKILL.md",
                "---  \nname: s\n---\n\n    code\n\n---\nmore\n\n");
        assertEquals("s", content.name());
        assertEquals("    code\n\n---\nmore", content.body());
        assertEquals("", FrontMatter.parse("s/SKILL.md", "---\n---").body());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "description: Use when: always",
        "description: ends with:",
        "description: ok\n  but: not here",
        "description: [a, b]",
        "description: {a: b}",
        "description: *alias",
        "description: &anchor text",
        "description: !!str text",
        "description: @text",
        "description: `text`",
        "description: %text",
        "description: - item",
        "description:\n  - item",
        "description:\n  key: value",
        "description: one # comment\n  two",
        "description: \"never closed",
        "description: \"two\n  lines\"",
        "description: 'never closed",
        "description: \"a\" b",
        "description: \"a\"# b",
        "description: \"a\"\n  b",
        "description: \"\\q\"",
        "description: \"\\u12\"",
        "description: \"\\u+123\"",
        "description: \"\\",
        "description: |2\n    text",
        "description: | text",
        "description: |\n\ttext",
        "description: |\n    a\n  b",
        "description: a\ndescription: b",
        "license: a\nlicense: b",
        "  description: indented",
        "description:text",
        "\"description\": text",
        "? description",
        "just text",
        "- description: a",
        "<<: *base",
        "..."
    })
    void refusesWhatItCannotReadForCertain(String yaml) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> description(yaml));
        assertTrue(e.getMessage().startsWith("s/SKILL.md line "), e.getMessage());
    }

    @Test
    void namesTheLineOfAnError() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> description("name: s\n\ndescription: a: b"));
        assertTrue(e.getMessage().startsWith("s/SKILL.md line 4: "), e.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "# Title", "\n---\nname: s\n---", "----\nname: s\n----",
        "---\nname: s", "---\nname: s\n ---\n", "---"})
    void needsFrontMatter(String text) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> FrontMatter.parse("s/SKILL.md", text));
        assertTrue(e.getMessage().startsWith("s/SKILL.md "), e.getMessage());
    }

    private static String description(String yaml) {
        return FrontMatter.parse("s/SKILL.md", "---\n" + yaml + "\n---\nbody").description();
    }
}
