// SPDX-License-Identifier: Apache-2.0
package io.vectis.command;

import java.util.Objects;

/** Start a planned sprint, the one active sprint its board may have. */
public record StartSprint(String workspace, String sprint, String origin) {

    public StartSprint {
        Objects.requireNonNull(workspace, "workspace");
        Objects.requireNonNull(sprint, "sprint");
    }
}
