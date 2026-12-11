// SPDX-License-Identifier: Apache-2.0
package io.vectis.command;

/**
 * A change of a sprint's scope conflicts with the current state: the sprint is completed, the item
 * is in a completed sprint or another one than the change names, or it is on another board. A
 * sprint's own transitions refuse with {@link SprintStateConflictException}.
 */
public final class SprintScopeException extends CommandException {

    SprintScopeException(String message) {
        super(message);
    }
}
