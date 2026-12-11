// SPDX-License-Identifier: Apache-2.0
package io.vectis.command;

import java.util.Objects;

/**
 * Put an item in a sprint's scope, or take it out to the backlog.
 *
 * @param expectedVersion the item's version the change is made against; null is refused
 * @param in              true to put the item in the sprint, false to take it out
 */
public record ScopeItem(String workspace, String sprint, String item, Long expectedVersion, boolean in,
                        String origin) {

    public ScopeItem {
        Objects.requireNonNull(workspace, "workspace");
        Objects.requireNonNull(sprint, "sprint");
        Objects.requireNonNull(item, "item");
    }
}
