// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Apps That Matter

package uk.appsthatmatter.langbraid.core.skill;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import uk.appsthatmatter.langbraid.core.tool.Tool;
import uk.appsthatmatter.langbraid.core.tool.ToolEffect;
import uk.appsthatmatter.langbraid.core.tool.Tools;

class SkillTest {

    private static final Skill SKILL = Skill.of("refunds", "Handles refunds", "Be fair.");

    record Input(String id) {}

    @Test
    void holdsWhatItWasGiven() {
        Tool pay = tool("pay", "Pays", ToolEffect.SIDE_EFFECT);
        Skill skill = SKILL.withTools(pay).withTools(List.of(tool("a", "A", ToolEffect.READ_ONLY)))
                .withResource("b.md", "B").withResource("a/c.md", "C");

        assertEquals("refunds", skill.name());
        assertEquals("Handles refunds", skill.description());
        assertEquals("Be fair.", skill.instructions());
        assertEquals(pay, skill.tools().get(0));
        assertEquals(ToolEffect.SIDE_EFFECT, skill.tools().get(0).spec().effect());
        assertEquals(List.of("a/c.md", "b.md"), skill.resources());
        assertEquals("C", skill.readResource("a/c.md"));
        assertEquals("B", skill.readResource("./b.md"));
        assertEquals(List.of(), SKILL.resources());
        assertEquals(List.of(), SKILL.tools());
    }

    @Test
    void hashChangesWithEverythingTheModelCouldSee() {
        List<Skill> different = List.of(
                SKILL,
                Skill.of("refund", "Handles refunds", "Be fair."),
                Skill.of("refunds", "Handles refund", "Be fair."),
                Skill.of("refunds", "Handles refunds", "Be fair"),
                SKILL.withTools(tool("pay", "Pays", ToolEffect.SIDE_EFFECT)),
                SKILL.withTools(tool("pay", "Pays!", ToolEffect.SIDE_EFFECT)),
                SKILL.withTools(tool("pay", "Pays", ToolEffect.IDEMPOTENT)),
                SKILL.withResource("a", "x"),
                SKILL.withResource("b", "x"),
                SKILL.withResource("a", "y"),
                SKILL.withResource("a", "x").withResource("b", "x"));
        Set<String> hashes = new HashSet<>();
        different.forEach(skill -> hashes.add(skill.contentHash()));
        assertEquals(different.size(), hashes.size());
    }

    @Test
    void hashIsTheSameForTheSameContent() {
        assertEquals("sha256:dd084e31d4a17c845c6b7c394cfc9e6118c6844ef74d3e53f9ca67270a974c8d",
                SKILL.withResource("a", "x").contentHash());
        assertEquals(SKILL.withResource("a", "x").withResource("b", "y").contentHash(),
                SKILL.withResource("b", "y").withResource("a", "x").contentHash());
        assertEquals(Skill.of("s", "d", "one\ntwo\nthree").contentHash(),
                Skill.of("s", " d\r\n", "\uFEFFone\r\ntwo\rthree").contentHash());
    }

    @Test
    void servesTheTextThatWasHashed() {
        Skill skill = Skill.of("s", "d", "a\r\nb").withResource("r", "\uFEFFc\r\nd");
        assertEquals("a\nb", skill.instructions());
        assertEquals("c\nd", skill.readResource("r"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "Refunds", "-a", "a-", "a--b", "a_b", "a b", "a/b", "..", "é",
        "a\n",
        "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"})
    void refusesInvalidNames(String name) {
        assertThrows(IllegalArgumentException.class, () -> Skill.of(name, "d", "i"));
    }

    @Test
    void refusesEmptyOverlongAndInvalidText() {
        assertThrows(IllegalArgumentException.class, () -> Skill.of("s", " \n", "i"));
        assertThrows(IllegalArgumentException.class, () -> Skill.of("s", "d", " \n"));
        assertThrows(IllegalArgumentException.class, () -> Skill.of("s", "x".repeat(1025), "i"));
        assertThrows(IllegalArgumentException.class, () -> Skill.of("s", "d", "\0"));
        assertThrows(IllegalArgumentException.class, () -> Skill.of("s", "d", "\uD83D"));
        assertEquals(2048, Skill.of("s", "\uD83D\uDE00".repeat(1024), "i").description().length());
        assertEquals("1a-b2", Skill.of("1a-b2", "d", "i").name());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "/", "/etc/passwd", "..", "../a", "a/../b", "a/..", "./../a",
        "././a",
        "a//b", "a/", ".", "a/./b", "a\\b", "..\\a", "C:\\a", "\\\\host\\share", "a\0b", "a\nb"})
    void refusesPathsThatCouldLeaveTheSkill(String path) {
        assertThrows(IllegalArgumentException.class, () -> SKILL.withResource(path, "x"));
        assertThrows(IllegalArgumentException.class, () -> SKILL.readResource(path));
    }

    @Test
    void refusesRepeatedResourcesAndTools() {
        Skill skill = SKILL.withResource("caf\u00e9", "x");
        assertThrows(IllegalArgumentException.class, () -> skill.withResource("cafe\u0301", "y"));
        assertEquals("x", skill.readResource("cafe\u0301"));
        Tool tool = tool("pay", "Pays", ToolEffect.READ_ONLY);
        assertThrows(IllegalArgumentException.class, () -> SKILL.withTools(tool, tool));
    }

    @Test
    void toStringLeavesOutContent() {
        Skill skill = Skill.of("s", "SECRET", "SECRET").withResource("r", "SECRET");
        assertFalse(skill.toString().contains("SECRET"));
        assertTrue(skill.toString().contains("name=s"));
        assertEquals("Skills[refunds, s]", Skills.of(skill, SKILL).toString());
    }

    @Test
    void findsSkillsByName() {
        Skill other = Skill.of("a", "d", "i");
        Skills skills = Skills.of(SKILL, other);
        assertEquals(List.of(other, SKILL), skills.all());
        assertEquals(SKILL, skills.find("refunds").orElseThrow());
        assertTrue(skills.find("../refunds").isEmpty());
        assertThrows(IllegalArgumentException.class, () -> Skills.of(SKILL, SKILL));
    }

    @Test
    void addsToolsToOneSkill() {
        Tool tool = tool("pay", "Pays", ToolEffect.SIDE_EFFECT);
        Skills skills = Skills.of(SKILL);
        Skills changed = skills.withTools("refunds", tool);
        assertEquals(List.of(tool), changed.find("refunds").orElseThrow().tools());
        assertNotEquals(SKILL.contentHash(), changed.all().get(0).contentHash());
        assertEquals(List.of(), skills.all().get(0).tools());
        assertThrows(IllegalArgumentException.class, () -> skills.withTools("other", tool));
    }

    private static Tool tool(String name, String description, ToolEffect effect) {
        return Tools.of(name, description, Input.class, effect, (input, context) -> "ok");
    }
}
