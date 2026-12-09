// SPDX-License-Identifier: Apache-2.0
package io.vectis.command;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.vectis.domain.template.Violation;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

/** The rules a new sprint's own values follow: one value per row, kept or refused. */
class SprintRulesTest {

    // --- name ------------------------------------------------------------------------------------

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"S", "Sprint 12", " padded "})
    void aNameWithTextOrNoneIsKept(String name) {
        assertEquals(List.of(), name(name));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "\t"})
    void aBlankNameIsRefused(String name) {
        assertEquals(List.of("name:required"), codes(name(name)));
    }

    @Test
    void aNameOfTheLongestLengthIsKept() {
        assertEquals(List.of(), name("n".repeat(SprintRules.NAME_MAX)));
    }

    @Test
    void aNameOneCharacterTooLongIsRefused() {
        assertEquals(List.of("name:tooLong"), codes(name("n".repeat(SprintRules.NAME_MAX + 1))));
    }

    // --- goal ------------------------------------------------------------------------------------

    @Test
    void aGoalOfTheLongestLengthIsKept() {
        assertEquals(List.of(), goal("g".repeat(SprintRules.GOAL_MAX)));
    }

    @Test
    void aGoalOneCharacterTooLongIsRefused() {
        assertEquals(List.of("goal:tooLong"), codes(goal("g".repeat(SprintRules.GOAL_MAX + 1))));
    }

    // --- planned days ----------------------------------------------------------------------------

    /** A start, an end, and whether the pair is kept. */
    static Stream<Arguments> days() {
        return Stream.of(
                Arguments.of(null, null, true),
                Arguments.of("2026-12-14", null, true),
                Arguments.of(null, "2026-12-27", true),
                Arguments.of("2026-12-14", "2026-12-14", true),
                Arguments.of("2026-12-14", "2026-12-27", true),
                Arguments.of("2026-12-27", "2026-12-14", false));
    }

    @ParameterizedTest
    @MethodSource("days")
    void anEndBeforeTheStartIsRefused(String start, String end, boolean kept) {
        List<Violation> out = new ArrayList<>();
        SprintRules.dates(start == null ? null : LocalDate.parse(start), end == null ? null : LocalDate.parse(end), out);
        assertEquals(kept ? List.of() : List.of("end:null"), codes(out));
    }

    private static List<Violation> name(String name) {
        List<Violation> out = new ArrayList<>();
        SprintRules.name(name, out);
        return out;
    }

    private static List<Violation> goal(String goal) {
        List<Violation> out = new ArrayList<>();
        SprintRules.goal(goal, out);
        return out;
    }

    private static List<String> codes(List<Violation> violations) {
        return violations.stream().map(v -> v.field() + ":" + v.code()).toList();
    }
}
