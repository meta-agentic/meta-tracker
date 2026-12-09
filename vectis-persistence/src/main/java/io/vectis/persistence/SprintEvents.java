// SPDX-License-Identifier: Apache-2.0
package io.vectis.persistence;

import io.vectis.domain.Sprint;
import io.vectis.persistence.WorkspaceEventLog.Event;
import io.vertx.core.json.JsonObject;
import java.time.Instant;
import java.time.ZoneOffset;

/**
 * The sprint events of the real-time transport's event contract: {@code sprint.created},
 * {@code sprint.started} and {@code sprint.completed}. Additive to the item events, which a client
 * that does not know them ignores. Each carries the sprint's full post-change state, as an item
 * event carries the item's.
 */
final class SprintEvents {

    static final String CREATED = "sprint.created";
    static final String STARTED = "sprint.started";
    static final String COMPLETED = "sprint.completed";

    private SprintEvents() {}

    static Event created(Sprint sprint) {
        return event(CREATED, sprint);
    }

    static Event started(Sprint sprint) {
        return event(STARTED, sprint);
    }

    static Event completed(Sprint sprint) {
        return event(COMPLETED, sprint);
    }

    private static Event event(String type, Sprint sprint) {
        return new Event(type, new JsonObject().put("sprint", representation(sprint)));
    }

    /** The sprint as a client holds it. */
    static JsonObject representation(Sprint sprint) {
        return new JsonObject()
                .put("id", sprint.id().toString())
                .put("key", sprint.key())
                .put("boardId", sprint.boardId().toString())
                .put("name", sprint.name())
                .put("status", sprint.status().name())
                .put("startedAt", at(sprint.startedAt()))
                .put("completedAt", at(sprint.completedAt()));
    }

    private static String at(Instant instant) {
        return instant == null ? null : WorkspaceEventLog.formatAt(instant.atOffset(ZoneOffset.UTC));
    }
}
