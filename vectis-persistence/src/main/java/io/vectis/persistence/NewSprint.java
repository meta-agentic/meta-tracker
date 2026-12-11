// SPDX-License-Identifier: Apache-2.0
package io.vectis.persistence;

import java.time.LocalDate;
import java.util.Objects;
import java.util.UUID;

/**
 * A sprint to create before it has a key: {@link SprintRepository#create} mints the key from the
 * workspace's counter. It starts {@code FUTURE}.
 *
 * @param name  its name, or null to be named by its key
 * @param goal  what it is for, or null
 * @param start the day it is planned to start, or null
 * @param end   the day it is planned to end, or null
 */
public record NewSprint(UUID workspaceId, UUID boardId, String name, String goal, LocalDate start, LocalDate end) {

    public NewSprint {
        Objects.requireNonNull(workspaceId, "workspaceId");
        Objects.requireNonNull(boardId, "boardId");
    }
}
