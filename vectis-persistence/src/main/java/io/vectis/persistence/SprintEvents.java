// SPDX-License-Identifier: Apache-2.0
package io.vectis.persistence;

import io.vectis.domain.Sprint;
import io.vectis.persistence.WorkspaceEventLog.Event;
import io.vertx.core.json.JsonObject;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;

/**
 * The sprint events of the real-time transport's event contract: {@code sprint.created},
 * {@code sprint.started} and {@code sprint.completed}. Additive to the item events, which a client
 * that does not know them ignores. Each carries the sprint's full post-change state, with the
 * names the HTTP view of a sprint uses ({@code key}, {@code name}, {@code state}, {@code goal},
 * {@code start}, {@code end}, {@code closed}), and its ids and lifecycle instants besides. An
 * import's sprint writes append none.
 */
final class SprintEvents {

    static final String CREATED = "sprint.created";
    static final String STARTED = "sprint.started";
    static final String COMPLETED = "sprint.completed";

    private SprintEvents() {}

    /** A sprint as stored: the lifecycle the domain holds, and its planning values. */
    record Stored(Sprint sprint, String goal, LocalDate start, LocalDate end, LocalDate closed) {
    }

    static Event created(Stored sprint) {
        return event(CREATED, sprint);
    }

    static Event started(Stored sprint) {
        return event(STARTED, sprint);
    }

    static Event completed(Stored sprint) {
        return event(COMPLETED, sprint);
    }

    private static Event event(String type, Stored sprint) {
        return new Event(type, new JsonObject().put("sprint", representation(sprint)));
    }

    /** The sprint as a client holds it. */
    static JsonObject representation(Stored stored) {
        Sprint sprint = stored.sprint();
        return new JsonObject()
                .put("id", sprint.id().toString())
                .put("key", sprint.key())
                .put("boardId", sprint.boardId().toString())
                .put("name", sprint.name())
                .put("state", sprint.status().name())
                .put("goal", stored.goal())
                .put("start", day(stored.start()))
                .put("end", day(stored.end()))
                .put("closed", day(stored.closed()))
                .put("startedAt", at(sprint.startedAt()))
                .put("completedAt", at(sprint.completedAt()));
    }

    private static String day(LocalDate date) {
        return date == null ? null : date.toString();
    }

    private static String at(Instant instant) {
        return instant == null ? null : WorkspaceEventLog.formatAt(instant.atOffset(ZoneOffset.UTC));
    }
}
