// SPDX-License-Identifier: Apache-2.0
package io.vectis.command;

import java.time.LocalDate;
import java.util.Objects;

/**
 * Create a planned sprint in a workspace. Its key is minted: {@code <workspace key>-S<n>}.
 *
 * @param workspace the workspace's key
 * @param board     the key of the board whose items it scopes, or null for the workspace's first board
 * @param name      its name, or null to be named by its key
 * @param goal      what it is for, or null
 * @param start     the day it is planned to start, or null
 * @param end       the day it is planned to end, or null; not before {@code start}
 * @param origin    the writer's tag, recorded on the event
 */
public record CreateSprint(String workspace, String board, String name, String goal, LocalDate start, LocalDate end,
                           String origin) {

    public CreateSprint {
        Objects.requireNonNull(workspace, "workspace");
    }
}
