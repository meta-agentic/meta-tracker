// SPDX-License-Identifier: Apache-2.0
package io.vectis.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.quarkus.test.junit.QuarkusTest;
import io.vectis.domain.Board;
import io.vectis.domain.BoardColumn;
import io.vectis.domain.Sprint;
import io.vectis.domain.SprintStatus;
import io.vectis.domain.TimeOrderedId;
import io.vectis.domain.Workspace;
import io.vertx.mutiny.sqlclient.Pool;
import io.vertx.mutiny.sqlclient.Tuple;
import io.vertx.pgclient.PgException;
import jakarta.inject.Inject;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * A sprint's key names it in its workspace: the store keeps it unique there, across boards, and an
 * import never overwrites a sprint made in Vectis that holds a key the source brings, on the board
 * it imports into or on another, while it still updates the sprints it brought itself.
 */
@QuarkusTest
class SprintKeyUniquenessTest {

    private static final TemplateRef SCRUM = TemplateRef.parse("scrum@1");
    private static final AtomicInteger KEY_SEQ = new AtomicInteger();

    @Inject WorkspaceRepository workspaces;
    @Inject BoardRepository boards;
    @Inject SprintRepository sprints;
    @Inject ItemRepository items;
    @Inject Pool pool;

    private record Fixture(Workspace workspace, Board board) {

        String key(int n) {
            return workspace.key() + "-S" + n;
        }
    }

    private Fixture newWorkspace() {
        ProvisionedWorkspace p = workspaces.provision(
                Workspace.create("SU" + KEY_SEQ.incrementAndGet(), "Sprint keys"), null, SCRUM, null)
                .await().indefinitely();
        return new Fixture(p.workspace(), p.board());
    }

    private Board secondBoard(Fixture f) {
        return boards.insert(Board.create(f.workspace().id(), "Second",
                List.of(BoardColumn.create("todo", "To Do", 0)))).await().indefinitely();
    }

    private Sprint madeHere(Fixture f, UUID boardId) {
        return sprints.create(new NewSprint(f.workspace().id(), boardId, "Made here", null, null, null), null)
                .await().indefinitely();
    }

    private SprintImportResult importSprint(Fixture f, String key, SprintStatus status, String goal) {
        return sprints.upsertImported(f.board().id(), List.of(new ImportedSprint(key, status, null, null, null, goal)),
                "vault-import").await().indefinitely();
    }

    private void rawSprint(UUID boardId, String key) {
        pool.preparedQuery("insert into sprint (id, board_id, key, name) values ($1, $2, $3, $3)")
                .execute(Tuple.of(TimeOrderedId.next(), boardId, key)).await().indefinitely();
    }

    private long count(Fixture f, String key) {
        return pool.preparedQuery("select count(*) as n from sprint where workspace_id = $1 and key = $2")
                .execute(Tuple.of(f.workspace().id(), key)).await().indefinitely().iterator().next().getLong("n");
    }

    // --- the store -------------------------------------------------------------------------------

    @Test
    void aKeyHeldOnOneBoardIsRefusedOnAnotherBoardOfTheWorkspace() {
        Fixture f = newWorkspace();
        rawSprint(f.board().id(), "SHARED-S1");
        PgException refused = assertInstanceOf(PgException.class, assertThrows(RuntimeException.class,
                () -> rawSprint(secondBoard(f).id(), "SHARED-S1")));
        assertEquals("sprint_workspace_key_key", refused.getConstraint());
    }

    @Test
    void theSameKeyInAnotherWorkspaceIsAnotherSprint() {
        Fixture one = newWorkspace();
        Fixture two = newWorkspace();
        rawSprint(one.board().id(), "SAME-S1");
        rawSprint(two.board().id(), "SAME-S1");
        assertEquals(List.of(1L, 1L), List.of(count(one, "SAME-S1"), count(two, "SAME-S1")));
    }

    @Test
    void aSprintTakesTheWorkspaceOfItsBoard() {
        Fixture f = newWorkspace();
        Sprint sprint = madeHere(f, f.board().id());
        assertEquals(f.workspace().id(), pool.preparedQuery("select workspace_id from sprint where id = $1")
                .execute(Tuple.of(sprint.id())).await().indefinitely().iterator().next().getUUID("workspace_id"));
    }

    @Test
    void aSprintCannotNameAWorkspaceOtherThanItsBoards() {
        Fixture f = newWorkspace();
        Fixture other = newWorkspace();
        PgException refused = assertInstanceOf(PgException.class, assertThrows(RuntimeException.class,
                () -> pool.preparedQuery("""
                                insert into sprint (id, board_id, workspace_id, key, name) values ($1, $2, $3, 'X-S1', 'X')
                                """)
                        .execute(Tuple.of(TimeOrderedId.next(), f.board().id(), other.workspace().id()))
                        .await().indefinitely()));
        assertEquals("sprint_board_workspace_fkey", refused.getConstraint());
    }

    // --- the import against a sprint made here -------------------------------------------------------

    @Test
    void anImportSkipsAKeyANativeSprintHoldsOnTheSameBoard() {
        Fixture f = newWorkspace();
        Sprint mine = madeHere(f, f.board().id());
        SprintImportResult result = importSprint(f, mine.key(), SprintStatus.COMPLETED, "From the vault");
        Sprint after = sprints.findByKey(f.workspace().id(), mine.key()).await().indefinitely().orElseThrow();
        assertEquals(List.of(List.of(mine.key()), 0, 0), List.of(result.skipped(), result.created(), result.updated()));
        assertEquals(mine, after);
    }

    @Test
    void anImportSkipsAKeyANativeSprintHoldsOnAnotherBoard() {
        Fixture f = newWorkspace();
        Sprint mine = madeHere(f, secondBoard(f).id());
        SprintImportResult result = importSprint(f, mine.key(), SprintStatus.FUTURE, null);
        assertEquals(List.of(List.of(mine.key()), 1L), List.of(result.skipped(), count(f, mine.key())));
        assertEquals(mine, sprints.findByKey(f.workspace().id(), mine.key()).await().indefinitely().orElseThrow());
    }

    @Test
    void aReImportUpdatesASprintTheImportBrought() {
        Fixture f = newWorkspace();
        importSprint(f, f.key(7), SprintStatus.FUTURE, null);
        SprintImportResult again = importSprint(f, f.key(7), SprintStatus.COMPLETED, "Done in the vault");
        assertEquals(List.of(List.of(), 0, 1), List.of(again.skipped(), again.created(), again.updated()));
        assertEquals(SprintStatus.COMPLETED,
                sprints.findByKey(f.workspace().id(), f.key(7)).await().indefinitely().orElseThrow().status());
    }

    @Test
    void anImportWritesTheKeysANativeSprintDoesNotHold() {
        Fixture f = newWorkspace();
        Sprint mine = madeHere(f, f.board().id());
        SprintImportResult result = sprints.upsertImported(f.board().id(), List.of(
                new ImportedSprint(mine.key(), SprintStatus.FUTURE, null, null, null, null),
                new ImportedSprint(f.key(9), SprintStatus.FUTURE, null, null, null, null)), "vault-import")
                .await().indefinitely();
        assertEquals(List.of(List.of(mine.key()), 1), List.of(result.skipped(), result.created()));
    }

    @Test
    void anImportedItemNamingANativeSprintStaysInTheBacklog() {
        Fixture f = newWorkspace();
        Sprint mine = madeHere(f, f.board().id());
        String item = f.workspace().key() + "-1";
        items.upsertAll(f.board().id(), List.of(new ImportedItem(item, "Imported", "todo", "a", Map.of(),
                mine.key())), "vault-import").await().indefinitely();
        assertNull(items.findPlaced(f.workspace().id(), item).await().indefinitely().orElseThrow().sprintKey());
    }
}
