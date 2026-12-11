// SPDX-License-Identifier: Apache-2.0
package io.vectis.command;

import io.vectis.domain.template.Violation;
import java.time.LocalDate;
import java.util.List;

/**
 * The rules a new sprint's own values follow, whatever the channel. Each check adds its violations
 * to the list it is given, so that one refusal names everything that is wrong.
 */
final class SprintRules {

    static final int NAME_MAX = 200;
    static final int GOAL_MAX = 2000;

    private SprintRules() {
    }

    /** A name, if one is given: a sprint without one is named by its key. */
    static void name(String name, List<Violation> out) {
        if (name == null) {
            return;
        }
        if (name.isBlank()) {
            out.add(ItemRules.violation("name", "required", "a sprint's name is not blank; leave it out to name the"
                    + " sprint by its key"));
        } else if (name.codePointCount(0, name.length()) > NAME_MAX) {
            out.add(ItemRules.violation("name", "tooLong", "a sprint's name has at most " + NAME_MAX + " characters"));
        }
    }

    /** A goal, if one is given. */
    static void goal(String goal, List<Violation> out) {
        if (goal != null && goal.codePointCount(0, goal.length()) > GOAL_MAX) {
            out.add(ItemRules.violation("goal", "tooLong", "a sprint's goal has at most " + GOAL_MAX + " characters"));
        }
    }

    /** The planned days, if both are given: the end is not before the start. */
    static void dates(LocalDate start, LocalDate end, List<Violation> out) {
        if (start != null && end != null && end.isBefore(start)) {
            out.add(ItemRules.violation("end", "a sprint ends on or after the day it starts; got " + start + " to "
                    + end));
        }
    }
}
