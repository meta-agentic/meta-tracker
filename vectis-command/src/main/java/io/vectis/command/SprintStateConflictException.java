// SPDX-License-Identifier: Apache-2.0
package io.vectis.command;

import io.vectis.domain.SprintStatus;
import java.util.Locale;

/**
 * A sprint's state does not allow the transition: only a planned sprint starts, only the active
 * sprint completes, and a board has one active sprint. The wording is the same whether the command
 * found the state before writing or the write found it under the lock after another write won.
 */
public final class SprintStateConflictException extends CommandException {

    private SprintStateConflictException(String message) {
        super(message);
    }

    /** Starting {@code sprint}, which is {@code state}. */
    static SprintStateConflictException notPlanned(String sprint, SprintStatus state) {
        return new SprintStateConflictException("sprint " + sprint + " is " + name(state)
                + "; only a planned sprint starts");
    }

    /** Completing {@code sprint}, which is {@code state}. */
    static SprintStateConflictException notActive(String sprint, SprintStatus state) {
        return new SprintStateConflictException("sprint " + sprint + " is " + name(state)
                + "; only the active sprint completes");
    }

    /** Starting {@code sprint} while {@code active} is active on its board; null if not known by key. */
    static SprintStateConflictException activeOnBoard(String sprint, String active) {
        String which = active == null ? "another sprint" : "sprint " + active;
        return new SprintStateConflictException("sprint " + sprint + " cannot start: " + which
                + " is active on its board, and a board has one active sprint; complete "
                + (active == null ? "it" : active) + " first");
    }

    /** "planned", "active", "completed", or "gone" for a sprint no longer stored. */
    static String name(SprintStatus state) {
        return state == null ? "gone" : switch (state) {
            case FUTURE -> "planned";
            case ACTIVE, COMPLETED -> state.name().toLowerCase(Locale.ROOT);
        };
    }
}
