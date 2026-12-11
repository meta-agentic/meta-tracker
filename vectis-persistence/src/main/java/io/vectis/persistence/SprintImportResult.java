// SPDX-License-Identifier: Apache-2.0
package io.vectis.persistence;

import java.util.List;

/**
 * What an import wrote of its sprints: those created, those updated, those already as the import
 * has them, and the keys it skipped because a sprint made in Vectis holds them, which an import
 * never overwrites.
 */
public record SprintImportResult(int created, int updated, int unchanged, List<String> skipped) {

    public SprintImportResult {
        skipped = List.copyOf(skipped);
    }
}
