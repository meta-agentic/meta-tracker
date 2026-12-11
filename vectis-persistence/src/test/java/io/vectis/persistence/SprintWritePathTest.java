// SPDX-License-Identifier: Apache-2.0
package io.vectis.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.quarkus.test.junit.QuarkusTest;
import io.smallrye.mutiny.Uni;
import io.vectis.domain.Board;
import io.vectis.domain.BoardColumn;
import io.vectis.domain.Item;
import io.vectis.domain.Sprint;
import io.vectis.domain.SprintStatus;
import io.vectis.domain.Workspace;
import io.vertx.core.json.JsonObject;
import io.vertx.mutiny.sqlclient.Pool;
import io.vertx.mutiny.sqlclient.Tuple;
import jakarta.inject.Inject;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * A sprint's writes through the workspace's event log: the key a sprint made in Vectis is minted,
 * the events its creation, start and completion append, the completion that moves the unfinished
 * items it picks under the lock, an item's versioned move into and out of a sprint, and the refusal
 * of every client sprint write on a workspace bound to a backlog source.
 */
@QuarkusTest
class SprintWritePathTest {

    private static final TemplateRef SCRUM = TemplateRef.parse("scrum@1");
    private static final AtomicInteger KEY_SEQ = new AtomicInteger();

    @Inject WorkspaceRepository workspaces;
    @Inject BoardRepository boards;
    @Inject SprintRepository sprints;
    @Inject ItemRepository items;
    @Inject Pool pool;

    private record Fixture(Workspace workspace, Board board) {

        UUID column(String key) {
            return board.columns().stream().filter(c -> c.key().equals(key)).findFirst().orElseThrow().id();
        }

        NewSprint draft(String name) {
            return new NewSprint(workspace.id(), board.id(), name, null, null, null);
        }
    }

    private Fixture newWorkspace() {
        ProvisionedWorkspace p = workspaces.provision(
                Workspace.create("SW" + KEY_SEQ.incrementAndGet(), "Sprint writes"), null, SCRUM, null)
                .await().indefinitely();
        return new Fixture(p.workspace(), p.board());
    }

    private Sprint create(Fixture f, String name) {
        return sprints.create(f.draft(name), "tab-1").await().indefinitely();
    }

    private Sprint active(Fixture f) {
        return sprints.start(create(f, "Active").start(), "tab-1").await().indefinitely();
    }

    private Item item(Fixture f, String column) {
        return items.create(new NewItem(f.workspace().id(), f.board().id(), f.column(column), "Item", null, Map.of()),
                "tab-1").await().indefinitely();
    }

    private Item inSprint(Fixture f, Sprint sprint, String column) {
        Item item = item(f, column);
        return items.moveToSprint(item, sprint.id(), item.version(), "tab-1").await().indefinitely();
    }

    private Item stored(Item item) {
        return items.findById(item.id()).await().indefinitely().orElseThrow();
    }

    private long workspaceColumn(Fixture f, String column) {
        return pool.preparedQuery("select " + column + " from workspace where id = $1")
                .execute(Tuple.of(f.workspace().id())).await().indefinitely().iterator().next().getLong(column);
    }

    private JsonObject lastEvent(Fixture f) {
        return new JsonObject(pool.preparedQuery("""
                        select payload from workspace_event where workspace_id = $1 order by seq desc limit 1
                        """).execute(Tuple.of(f.workspace().id())).await().indefinitely().iterator().next()
                .getString("payload"));
    }

    private static Throwable failure(Uni<?> write) {
        return assertThrows(RuntimeException.class, () -> write.await().indefinitely());
    }

    // --- the minted key --------------------------------------------------------------------------

    @Test
    void theFirstSprintOfAWorkspaceIsNumberedOne() {
        Fixture f = newWorkspace();
        assertEquals(f.workspace().key() + "-S1", create(f, "First").key());
    }

    @Test
    void theNextSprintTakesTheNextNumber() {
        Fixture f = newWorkspace();
        create(f, "First");
        assertEquals(f.workspace().key() + "-S2", create(f, "Second").key());
    }

    @Test
    void theBoardsOfAWorkspaceShareOneCounter() {
        Fixture f = newWorkspace();
        create(f, "First");
        Board second = boards.insert(Board.create(f.workspace().id(), "Second",
                List.of(BoardColumn.create("todo", "To Do", 0)))).await().indefinitely();
        Sprint other = sprints.create(new NewSprint(f.workspace().id(), second.id(), "Other", null, null, null), null)
                .await().indefinitely();
        assertEquals(f.workspace().key() + "-S2", other.key());
    }

    @Test
    void aKeyAnImportBringsMovesTheCounterOn() {
        Fixture f = newWorkspace();
        sprints.upsertImported(f.board().id(), List.of(new ImportedSprint(f.workspace().key() + "-S7",
                SprintStatus.FUTURE, null, null, null, null)), "vault-import").await().indefinitely();
        assertEquals(f.workspace().key() + "-S8", create(f, "After the import").key());
    }

    @Test
    void aDraftWithoutANameIsNamedByItsKey() {
        Fixture f = newWorkspace();
        Sprint sprint = create(f, null);
        assertEquals(sprint.key(), sprint.name());
    }

    @Test
    void aDraftKeepsItsGoalAndPlannedDays() {
        Fixture f = newWorkspace();
        Sprint sprint = sprints.create(new NewSprint(f.workspace().id(), f.board().id(), "Planned", "Ship it",
                LocalDate.parse("2026-12-14"), LocalDate.parse("2026-12-27")), null).await().indefinitely();
        SprintSummary summary = sprints.findSummary(f.workspace().id(), sprint.key()).await().indefinitely()
                .orElseThrow();
        assertEquals(List.of("Ship it", "2026-12-14", "2026-12-27"),
                List.of(summary.goal(), summary.start().toString(), summary.end().toString()));
    }

    @Test
    void aSprintThatAlreadyHasAKeyIsNotInserted() {
        Fixture f = newWorkspace();
        Sprint keyed = new Sprint(UUID.randomUUID(), f.board().id(), "X-S1", "Keyed", SprintStatus.FUTURE, null,
                null);
        assertInstanceOf(IllegalArgumentException.class, failure(sprints.insert(keyed)));
    }

    @Test
    void aSprintIsFoundByItsKeyInItsWorkspaceOnly() {
        Fixture mine = newWorkspace();
        Fixture other = newWorkspace();
        Sprint sprint = create(mine, "Mine");
        assertEquals(List.of(true, false), List.of(
                sprints.findByKey(mine.workspace().id(), sprint.key()).await().indefinitely().isPresent(),
                sprints.findByKey(other.workspace().id(), sprint.key()).await().indefinitely().isPresent()));
    }

    // --- events ----------------------------------------------------------------------------------

    @Test
    void creationAppendsSprintCreatedWithTheSprintAsStored() {
        Fixture f = newWorkspace();
        Sprint sprint = create(f, "First");
        JsonObject event = lastEvent(f);
        assertEquals("sprint.created", event.getString("type"));
        assertEquals(new JsonObject().put("id", sprint.id().toString()).put("key", sprint.key())
                        .put("boardId", f.board().id().toString()).put("name", "First").put("state", "FUTURE")
                        .putNull("goal").putNull("start").putNull("end").putNull("closed")
                        .putNull("startedAt").putNull("completedAt"),
                event.getJsonObject("sprint"));
    }

    @Test
    void theCreatedEventCarriesTheGoalAndPlannedDays() {
        Fixture f = newWorkspace();
        sprints.create(new NewSprint(f.workspace().id(), f.board().id(), "Planned", "Ship it",
                LocalDate.parse("2026-12-14"), LocalDate.parse("2026-12-27")), null).await().indefinitely();
        JsonObject sprint = lastEvent(f).getJsonObject("sprint");
        assertEquals(List.of("Ship it", "2026-12-14", "2026-12-27"),
                List.of(sprint.getString("goal"), sprint.getString("start"), sprint.getString("end")));
    }

    @Test
    void theCompletedEventCarriesTheDayItClosed() {
        Fixture f = newWorkspace();
        Sprint completed = sprints.complete(active(f).complete(), List.of(), null).await().indefinitely();
        assertEquals(completed.completedAt().atZone(java.time.ZoneOffset.UTC).toLocalDate().toString(),
                lastEvent(f).getJsonObject("sprint").getString("closed"));
    }

    @Test
    void theStartStampsTheDayItStartedOnASprintWithoutAPlannedStart() {
        Fixture f = newWorkspace();
        Sprint started = active(f);
        SprintSummary summary = sprints.findSummary(f.workspace().id(), started.key()).await().indefinitely()
                .orElseThrow();
        assertEquals(started.startedAt().atZone(java.time.ZoneOffset.UTC).toLocalDate(), summary.start());
    }

    @Test
    void theStartKeepsAPlannedStart() {
        Fixture f = newWorkspace();
        Sprint planned = sprints.create(new NewSprint(f.workspace().id(), f.board().id(), "Planned", null,
                LocalDate.parse("2020-01-06"), null), null).await().indefinitely();
        sprints.start(planned.start(), null).await().indefinitely();
        assertEquals(LocalDate.parse("2020-01-06"), sprints.findSummary(f.workspace().id(), planned.key())
                .await().indefinitely().orElseThrow().start());
    }

    @Test
    void theStartAppendsSprintStarted() {
        Fixture f = newWorkspace();
        active(f);
        JsonObject event = lastEvent(f);
        assertEquals(List.of("sprint.started", "ACTIVE"),
                List.of(event.getString("type"), event.getJsonObject("sprint").getString("state")));
        assertNotNull(event.getJsonObject("sprint").getString("startedAt"));
    }

    @Test
    void theCompletionAppendsSprintCompleted() {
        Fixture f = newWorkspace();
        Sprint sprint = active(f);
        sprints.complete(sprint.complete(), List.of(), null, "tab-1").await().indefinitely();
        JsonObject event = lastEvent(f);
        assertEquals(List.of("sprint.completed", "COMPLETED", "tab-1"), List.of(event.getString("type"),
                event.getJsonObject("sprint").getString("state"), event.getString("origin")));
    }

    @Test
    void theCompletionStampsTheDayItClosed() {
        Fixture f = newWorkspace();
        Sprint sprint = active(f);
        Sprint completed = sprints.complete(sprint.complete(), List.of(), null).await().indefinitely();
        SprintSummary summary = sprints.findSummary(f.workspace().id(), sprint.key()).await().indefinitely()
                .orElseThrow();
        assertEquals(completed.completedAt().atZone(java.time.ZoneOffset.UTC).toLocalDate(), summary.closed());
    }

    // --- completion that picks the unfinished items ------------------------------------------------

    @Test
    void completeLeavingMovesAnItemOutsideTheFinishedColumns() {
        Fixture f = newWorkspace();
        Sprint sprint = active(f);
        Item open = inSprint(f, sprint, "in-progress");
        sprints.completeLeaving(sprint.complete(), List.of(f.column("done")), null, null).await().indefinitely();
        assertNull(stored(open).sprintId());
    }

    @Test
    void completeLeavingKeepsAnItemInAFinishedColumn() {
        Fixture f = newWorkspace();
        Sprint sprint = active(f);
        Item done = inSprint(f, sprint, "done");
        sprints.completeLeaving(sprint.complete(), List.of(f.column("done")), null, null).await().indefinitely();
        assertEquals(sprint.id(), stored(done).sprintId());
    }

    @Test
    void completeLeavingMovesTheUnfinishedToTheNamedSprint() {
        Fixture f = newWorkspace();
        Sprint sprint = active(f);
        Sprint next = create(f, "Next");
        Item open = inSprint(f, sprint, "todo");
        sprints.completeLeaving(sprint.complete(), List.of(), next.id(), null).await().indefinitely();
        assertEquals(next.id(), stored(open).sprintId());
    }

    // --- an item's versioned move into and out of a sprint ------------------------------------------

    @Test
    void aMoveIntoAnOpenSprintRaisesTheVersion() {
        Fixture f = newWorkspace();
        Sprint sprint = create(f, "Open");
        Item item = item(f, "todo");
        Item moved = items.moveToSprint(item, sprint.id(), item.version(), null).await().indefinitely();
        assertEquals(List.of(sprint.id(), item.version() + 1), List.of(moved.sprintId(), moved.version()));
    }

    @Test
    void aMoveBackToTheBacklogClearsTheSprint() {
        Fixture f = newWorkspace();
        Item item = inSprint(f, create(f, "Open"), "todo");
        assertNull(items.moveToSprint(item, null, item.version(), null).await().indefinitely().sprintId());
    }

    @Test
    void aMoveAtAStaleVersionIsRefused() {
        Fixture f = newWorkspace();
        Sprint sprint = create(f, "Open");
        Item item = item(f, "todo");
        assertInstanceOf(ItemVersionConflictException.class,
                failure(items.moveToSprint(item, sprint.id(), item.version() + 1, null)));
    }

    @Test
    void aMoveIntoACompletedSprintIsRefused() {
        Fixture f = newWorkspace();
        Sprint sprint = active(f);
        sprints.complete(sprint.complete(), List.of(), null).await().indefinitely();
        Item item = item(f, "todo");
        assertInstanceOf(PlacementException.class, failure(items.moveToSprint(item, sprint.id(), item.version(), null)));
    }

    @Test
    void aMoveIntoASprintOfAnotherBoardIsRefused() {
        Fixture f = newWorkspace();
        Board second = boards.insert(Board.create(f.workspace().id(), "Second",
                List.of(BoardColumn.create("todo", "To Do", 0)))).await().indefinitely();
        Sprint elsewhere = sprints.create(new NewSprint(f.workspace().id(), second.id(), null, null, null, null), null)
                .await().indefinitely();
        Item item = item(f, "todo");
        assertInstanceOf(PlacementException.class,
                failure(items.moveToSprint(item, elsewhere.id(), item.version(), null)));
    }

    @Test
    void aMoveOutOfACompletedSprintIsRefused() {
        Fixture f = newWorkspace();
        Sprint sprint = active(f);
        Item done = inSprint(f, sprint, "done");
        sprints.complete(sprint.complete(), List.of(), null).await().indefinitely();
        Item current = stored(done);
        assertInstanceOf(PlacementException.class, failure(items.moveToSprint(current, null, current.version(), null)));
    }

    @Test
    void aMoveToWhereTheItemIsWritesNothing() {
        Fixture f = newWorkspace();
        Sprint sprint = create(f, "Open");
        Item item = inSprint(f, sprint, "todo");
        long head = workspaceColumn(f, "event_seq");
        Item same = items.moveToSprint(item, sprint.id(), item.version(), null).await().indefinitely();
        assertEquals(List.of(item.version(), head), List.of(same.version(), workspaceColumn(f, "event_seq")));
    }

    // --- a workspace bound to a backlog source ---------------------------------------------------

    /** A workspace with a planned and an active sprint, then bound to the vault. */
    private record Bound(Fixture fixture, Sprint planned, Sprint active) {
    }

    private Bound bound() {
        Fixture f = newWorkspace();
        Sprint planned = create(f, "Planned");
        Sprint active = active(f);
        workspaces.bindToSource(f.workspace().id(), "vault").await().indefinitely();
        return new Bound(f, planned, active);
    }

    /** One row per client write of {@link SprintRepository}, each overload its own row. */
    static Stream<Arguments> clientWrites() {
        return Stream.<Map.Entry<String, BiFunction<SprintRepository, Bound, Uni<?>>>>of(
                Map.entry("insert(Sprint)", (r, b) -> r.insert(Sprint.create(b.fixture().board().id(), "New"))),
                Map.entry("insert(Sprint,String)",
                        (r, b) -> r.insert(Sprint.create(b.fixture().board().id(), "New"), "tab-1")),
                Map.entry("create(NewSprint,String)", (r, b) -> r.create(b.fixture().draft("New"), "tab-1")),
                Map.entry("start(Sprint)", (r, b) -> r.start(b.planned().start())),
                Map.entry("start(Sprint,String)", (r, b) -> r.start(b.planned().start(), "tab-1")),
                Map.entry("complete(Sprint,List,UUID)", (r, b) -> r.complete(b.active().complete(), List.of(), null)),
                Map.entry("complete(Sprint,List,UUID,String)",
                        (r, b) -> r.complete(b.active().complete(), List.of(), null, "tab-1")),
                Map.entry("completeLeaving(Sprint,List,UUID,String)",
                        (r, b) -> r.completeLeaving(b.active().complete(), List.of(), null, "tab-1")))
                .map(row -> Arguments.of(row.getKey(), row.getValue()));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("clientWrites")
    void aClientWriteOnABoundWorkspaceIsRefusedAndWritesNothing(String write,
                                                               BiFunction<SprintRepository, Bound, Uni<?>> call) {
        Bound b = bound();
        long head = workspaceColumn(b.fixture(), "event_seq");
        long counter = workspaceColumn(b.fixture(), "sprint_seq");

        SourceBoundWorkspaceException refused = assertInstanceOf(SourceBoundWorkspaceException.class,
                failure(call.apply(sprints, b)));

        assertEquals("vault", refused.source());
        assertEquals(List.of(head, counter, SprintStatus.FUTURE, SprintStatus.ACTIVE), List.of(
                workspaceColumn(b.fixture(), "event_seq"), workspaceColumn(b.fixture(), "sprint_seq"),
                sprints.findById(b.planned().id()).await().indefinitely().orElseThrow().status(),
                sprints.findById(b.active().id()).await().indefinitely().orElseThrow().status()),
                "no event, no key drawn, no sprint changed");
    }

    /** The guard on the matrix above: a new client sprint write without a row fails here. */
    @Test
    void everyClientSprintWriteHasARowInTheBoundMatrix() {
        Set<String> rows = clientWrites().map(a -> (String) a.get()[0]).collect(Collectors.toSet());
        Set<String> writes = Arrays.stream(SprintRepository.class.getDeclaredMethods())
                .filter(m -> Modifier.isPublic(m.getModifiers()) && m.getReturnType() == Uni.class)
                .filter(m -> !m.getName().matches("(find|list|summaries|upsertImported|demoteActiveExcept).*"))
                .map(SprintWritePathTest::signature)
                .collect(Collectors.toSet());
        assertEquals(writes, rows);
    }

    private static String signature(Method m) {
        return m.getName() + Arrays.stream(m.getParameterTypes()).map(Class::getSimpleName)
                .collect(Collectors.joining(",", "(", ")"));
    }
}
