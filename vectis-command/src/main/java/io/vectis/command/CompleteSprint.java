// SPDX-License-Identifier: Apache-2.0
package io.vectis.command;

import java.util.Objects;

/**
 * Complete the active sprint. Its unfinished items, those not in an end state of the workflow
 * (an item ended without being delivered is finished), leave it for {@code moveTo}.
 *
 * @param moveTo the key of an open sprint of the same board the unfinished items go to, or null
 *               for the backlog
 */
public record CompleteSprint(String workspace, String sprint, String moveTo, String origin) {

    public CompleteSprint {
        Objects.requireNonNull(workspace, "workspace");
        Objects.requireNonNull(sprint, "sprint");
    }
}
