package io.vectis.persistence;

import io.smallrye.mutiny.Uni;
import io.vectis.domain.Item;
import io.vectis.domain.TimeOrderedId;
import io.vectis.persistence.WorkspaceEventLog.Change;
import io.vertx.core.json.JsonObject;
import io.vertx.mutiny.sqlclient.Pool;
import io.vertx.mutiny.sqlclient.Row;
import io.vertx.mutiny.sqlclient.RowSet;
import io.vertx.mutiny.sqlclient.Tuple;
import jakarta.enterprise.context.ApplicationScoped;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Non-blocking reads and writes for {@link Item}.
 *
 * <p>Every write goes through {@link WorkspaceEventLog}: it locks the workspace the target
 * belongs to, as the database records it, raises the item's {@code version}, and appends the
 * event describing the change in the same transaction. The methods that predate the event
 * log keep a variant without the writer's {@code Vectis-Origin} tag, which records
 * {@code null}. Every write is also scoped to the caller's {@code item.workspaceId()}: an item
 * that is not in that workspace is {@link ItemNotFoundException}, never a silent no-op, and a
 * board or column that does not belong where the item does is {@link PlacementException}.
 *
 * <p>The single-item writes are a client's, and a workspace bound to a backlog source refuses
 * them with {@link SourceBoundWorkspaceException}, checked under the workspace lock. The bulk
 * writes, {@link #insertAll} and {@link #upsertAll}, are the import's, which is how a bound
 * workspace changes.
 */
@ApplicationScoped
public class ItemRepository {

    static final String SELECT_COLUMNS =
            "id, workspace_id, board_id, column_id, key, title, rank, fields, sprint_id, version";

    private static final String INSERT = """
            insert into item (id, workspace_id, board_id, column_id, key, title, rank, fields, sprint_id)
            values ($1, $2, $3, $4, $5, $6, $7, $8, $9)
            """;

    private final Pool pool;
    private final WorkspaceEventLog log;

    public ItemRepository(Pool pool, WorkspaceEventLog log) {
        this.pool = pool;
        this.log = log;
    }

    public Uni<Item> insert(Item item) {
        return insert(item, null);
    }

    /**
     * Creates the item at version 1 and appends {@code item.created}. The stream is the
     * workspace of the item's board; the item must name that workspace, and its column must be
     * on that board.
     */
    public Uni<Item> insert(Item item, String origin) {
        return log.writeToBoard(item.boardId(), origin, scope -> {
            requireOwned(scope);
            requireBoardIn(scope, item.boardId(), item.workspaceId());
            return insertPlaced(scope, item);
        });
    }

    /**
     * Creates an item from {@code draft} at version 1 with the next key of its workspace,
     * {@code <workspace key>-<n>}, and appends {@code item.created}. {@code n} comes from the
     * workspace's counter, taken under the workspace lock: two creates never draw the same number,
     * and a number is never drawn twice, even after its item is deleted. Every insert keeps the
     * counter up with the keys it brings (V7's trigger), and the draw itself also steps past the
     * highest number an item of the workspace holds, so a counter left behind by a load that
     * skipped triggers still mints a free key. A draft without a rank takes the one its number gives
     * it, zero-padded as the import ranks an item by its key, so that {@code -9} sorts before
     * {@code -10}.
     *
     * <p>Fails with {@link PlacementException} if the board is not in the draft's workspace or the
     * column not on the board, and with {@link SourceBoundWorkspaceException} if the workspace is
     * bound to a backlog source; neither draws a number.
     */
    public Uni<Item> create(NewItem draft, String origin) {
        return log.writeToBoard(draft.boardId(), origin, scope -> {
            requireOwned(scope);
            requireBoardIn(scope, draft.boardId(), draft.workspaceId());
            return scope.connection()
                    .preparedQuery("""
                            update workspace w
                               set item_seq = greatest(w.item_seq, coalesce((select max(item_key_number(i.key, w.key))
                                                                              from item i
                                                                             where i.workspace_id = w.id), 0)) + 1
                             where w.id = $1
                            returning w.key, w.item_seq
                            """)
                    .execute(Tuple.of(scope.workspaceId()))
                    .chain(rows -> {
                        Row row = rows.iterator().next();
                        long number = row.getLong("item_seq");
                        return insertPlaced(scope, new Item(TimeOrderedId.next(), draft.workspaceId(), draft.boardId(),
                                draft.columnId(), row.getString("key") + "-" + number, draft.title(),
                                draft.rank() == null ? rankOf(number) : draft.rank(), draft.fields(), null, 1));
                    });
        });
    }

    /** The rank an item takes from the number in its key when it is given none. */
    static String rankOf(long number) {
        return String.format(Locale.ROOT, "%08d", number);
    }

    private static void requireBoardIn(WorkspaceEventLog.Scope scope, UUID boardId, UUID workspaceId) {
        if (!scope.workspaceId().equals(workspaceId)) {
            throw new PlacementException("board " + boardId + " is in workspace " + scope.workspaceId() + ", not "
                    + workspaceId);
        }
    }

    /**
     * A client's write on a workspace bound to a backlog source fails, read from the row the write
     * path has just locked.
     */
    private static void requireOwned(WorkspaceEventLog.Scope scope) {
        if (scope.source() != null) {
            throw new SourceBoundWorkspaceException(scope.workspaceId(), scope.source());
        }
    }

    /** Inserts {@code item} if its column is on its board, and describes it as created. */
    private static Uni<Change<Item>> insertPlaced(WorkspaceEventLog.Scope scope, Item item) {
        return scope.connection()
                .preparedQuery("""
                        insert into item (id, workspace_id, board_id, column_id, key, title, rank, fields, sprint_id)
                        select $1, $2, $3, $4, $5, $6, $7, $8, $9
                         where exists (select 1 from board_column c where c.id = $4 and c.board_id = $3)
                        returning\s""" + SELECT_COLUMNS)
                .execute(bind(item))
                .map(rows -> {
                    if (rows.rowCount() == 0) {
                        throw new PlacementException("column " + item.columnId() + " is not on board " + item.boardId());
                    }
                    Item saved = map(rows.iterator().next());
                    return Change.of(saved, ItemEvents.created(saved, scope.at()));
                });
    }

    /**
     * {@code Tuple.of} tops out at six values and {@code List.of} rejects the null
     * {@code sprintId} of a backlog item, so the nine-column bind goes through an array.
     */
    private static Tuple bind(Item item) {
        return Tuple.from(new Object[] {
            item.id(),
            item.workspaceId(),
            item.boardId(),
            item.columnId(),
            item.key(),
            item.title(),
            item.rank(),
            new JsonObject(item.fields()),
            item.sprintId()
        });
    }

    public Uni<Integer> insertAll(List<Item> items) {
        return insertAll(items, null);
    }

    /**
     * Inserts many items of one workspace in a single round trip — the import path. One
     * {@code resync} event with reason {@code bulk} describes the whole batch: watching
     * clients reload once instead of applying one event per row.
     *
     * <p>Fails with {@link IllegalArgumentException} if the items span more than one
     * workspace, and with {@link PlacementException} if any item's board is not in that
     * workspace or its column not on its board.
     */
    public Uni<Integer> insertAll(List<Item> items, String origin) {
        if (items.isEmpty()) {
            return Uni.createFrom().item(0);
        }
        UUID workspaceId = items.getFirst().workspaceId();
        if (items.stream().anyMatch(i -> !i.workspaceId().equals(workspaceId))) {
            return Uni.createFrom().failure(new IllegalArgumentException(
                    "a bulk insert writes into one workspace's stream; items span several"));
        }
        List<Tuple> batch = items.stream().map(ItemRepository::bind).toList();
        UUID[] boardIds = items.stream().map(Item::boardId).toArray(UUID[]::new);
        UUID[] columnIds = items.stream().map(Item::columnId).toArray(UUID[]::new);
        return log.writeToWorkspace(workspaceId, origin, scope -> scope.connection()
                .preparedQuery("""
                        select count(*) as placed
                          from unnest($1::uuid[], $2::uuid[]) as x (board_id, column_id)
                          join board b on b.id = x.board_id and b.workspace_id = $3
                          join board_column c on c.id = x.column_id and c.board_id = x.board_id
                        """)
                .execute(Tuple.of(boardIds, columnIds, workspaceId))
                .chain(placed -> {
                    if (placed.iterator().next().getLong("placed") != items.size()) {
                        return Uni.createFrom().failure(new PlacementException("a bulk insert names a board outside"
                                + " workspace " + workspaceId + " or a column outside its board"));
                    }
                    return scope.connection().preparedQuery(INSERT).executeBatch(batch)
                            .replaceWith(Change.of(items.size(), ItemEvents.bulk()));
                }));
    }

    /**
     * Writes an imported backlog into one board, creating the items it does not hold and updating
     * the ones whose column, title or fields differ, in one transaction under the workspace lock:
     * an upsert on {@code (workspace_id, key)}, so running it again with the same items writes
     * nothing, and an item that changed in the source changes its own row alone, one version up.
     * Rank is written when an item is created and kept afterwards. Items the import does not
     * name are left as they are. An item goes into the sprint its sprint key names only if an import
     * brought that sprint: a sprint made in Vectis never takes an imported item.
     *
     * <p>One {@code resync} event with reason {@code bulk} follows a run that wrote anything, and
     * none a run that wrote nothing. A column key that is not on the board is a
     * {@link PlacementException} and nothing is written; so is a key named twice
     * ({@link IllegalArgumentException}), which a single statement could not apply.
     */
    public Uni<ImportResult> upsertAll(UUID boardId, List<ImportedItem> items, String origin) {
        if (items.stream().map(ImportedItem::key).distinct().count() != items.size()) {
            return Uni.createFrom().failure(new IllegalArgumentException("an import names an item key twice"));
        }
        return log.writeToBoard(boardId, origin, scope -> scope.connection()
                .preparedQuery("select key, id from board_column where board_id = $1")
                .execute(Tuple.of(boardId))
                .chain(columns -> {
                    Map<String, UUID> columnIds = new HashMap<>();
                    columns.forEach(row -> columnIds.put(row.getString("key"), row.getUUID("id")));
                    int n = items.size();
                    UUID[] ids = new UUID[n];
                    UUID[] columnOf = new UUID[n];
                    String[] keys = new String[n];
                    String[] titles = new String[n];
                    String[] ranks = new String[n];
                    String[] fields = new String[n];
                    String[] sprintKeys = new String[n];
                    for (int i = 0; i < n; i++) {
                        ImportedItem item = items.get(i);
                        columnOf[i] = columnIds.get(item.columnKey());
                        if (columnOf[i] == null) {
                            return Uni.createFrom().failure(new PlacementException("column " + item.columnKey()
                                    + " is not on board " + boardId));
                        }
                        ids[i] = TimeOrderedId.next();
                        keys[i] = item.key();
                        titles[i] = item.title();
                        ranks[i] = item.rank();
                        fields[i] = new JsonObject(item.fields()).encode();
                        sprintKeys[i] = item.sprintKey();
                    }
                    return scope.connection().preparedQuery("""
                                    insert into item (id, workspace_id, board_id, column_id, key, title, rank, fields,
                                                      sprint_id)
                                    select x.id, $1, $2, x.column_id, x.key, x.title, x.rank, x.fields::jsonb,
                                           (select s.id from sprint s where s.board_id = $2 and s.key = x.sprint_key and s.imported)
                                      from unnest($3::uuid[], $4::uuid[], $5::text[], $6::text[], $7::text[], $8::text[],
                                                  $9::text[])
                                           as x (id, column_id, key, title, rank, fields, sprint_key)
                                    on conflict (workspace_id, key) do update
                                       set board_id = excluded.board_id, column_id = excluded.column_id,
                                           title = excluded.title, fields = excluded.fields,
                                           sprint_id = excluded.sprint_id,
                                           version = item.version + 1, updated_at = now()
                                     where (item.board_id, item.column_id, item.title, item.fields, item.sprint_id)
                                           is distinct from (excluded.board_id, excluded.column_id, excluded.title,
                                                             excluded.fields, excluded.sprint_id)
                                    returning (xmax = 0) as created
                                    """)
                            .execute(Tuple.from(new Object[] {
                                scope.workspaceId(), boardId, ids, columnOf, keys, titles, ranks, fields, sprintKeys}))
                            .map(rows -> {
                                int created = 0;
                                int updated = 0;
                                for (Row row : rows) {
                                    if (row.getBoolean("created")) {
                                        created++;
                                    } else {
                                        updated++;
                                    }
                                }
                                var result = new ImportResult(created, updated, n - created - updated);
                                return created + updated == 0
                                        ? Change.of(result)
                                        : Change.of(result, ItemEvents.bulk());
                            });
                }));
    }

    public Uni<Optional<Item>> findById(UUID id) {
        return pool.preparedQuery("select " + SELECT_COLUMNS + " from item where id = $1")
                .execute(Tuple.of(id))
                .map(rows -> rows.rowCount() == 0
                        ? Optional.<Item>empty()
                        : Optional.of(map(rows.iterator().next())));
    }

    /**
     * The item with this key in this workspace, with the keys of its board, column and sprint, or
     * empty if the workspace holds no item with that key: an item of another workspace is never
     * found through this one.
     */
    public Uni<Optional<PlacedItem>> findPlaced(UUID workspaceId, String key) {
        return pool.preparedQuery("select " + qualified("i") + PLACED_KEYS + """
                          from item i
                          join board b on b.id = i.board_id
                          join board_column c on c.id = i.column_id
                          left join sprint sp on sp.id = i.sprint_id
                         where i.workspace_id = $1 and i.key = $2
                        """)
                .execute(Tuple.of(workspaceId, key))
                .map(rows -> rows.rowCount() == 0
                        ? Optional.<PlacedItem>empty()
                        : Optional.of(placed(rows.iterator().next())));
    }

    /**
     * Every item in a column, in display order — the board read path, served by
     * {@code item_board_column_rank_idx} with no sort step.
     */
    public Uni<List<Item>> findByColumn(UUID boardId, UUID columnId) {
        return pool.preparedQuery("select " + SELECT_COLUMNS + """
                          from item
                         where board_id = $1 and column_id = $2
                         order by rank
                        """)
                .execute(Tuple.of(boardId, columnId))
                .map(ItemRepository::mapAll);
    }

    /** Every item on a board, ordered by column then rank — one query per board render. */
    public Uni<List<Item>> findByBoard(UUID boardId) {
        return pool.preparedQuery("""
                        select i.id, i.workspace_id, i.board_id, i.column_id,
                               i.key, i.title, i.rank, i.fields, i.sprint_id, i.version
                          from item i
                          join board_column c on c.id = i.column_id
                         where i.board_id = $1
                         order by c.ordinal, i.rank
                        """)
                .execute(Tuple.of(boardId))
                .map(ItemRepository::mapAll);
    }

    /**
     * Moves an item to a column at a rank. One row is written however far the card
     * travelled, which is the reason rank is a sparse string rather than an index.
     */
    public Uni<Item> move(Item item, UUID targetColumnId, String newRank) {
        return move(item, targetColumnId, newRank, null);
    }

    /**
     * {@link #move(Item, UUID, String)}, appending {@code item.moved}. The target column must
     * be on the item's board, or the move fails with {@link PlacementException}.
     */
    public Uni<Item> move(Item item, UUID targetColumnId, String newRank, String origin) {
        return log.writeToItem(item.id(), origin, scope -> requiringOwned(scope).connection()
                .preparedQuery("""
                        update item i set column_id = $1, rank = $2, version = i.version + 1, updated_at = now()
                          from board_column c
                         where i.id = $3 and i.workspace_id = $4 and c.id = $1 and c.board_id = i.board_id
                        returning\s""" + qualified("i"))
                .execute(Tuple.of(targetColumnId, newRank, item.id(), item.workspaceId()))
                .chain(rows -> rows.rowCount() == 1
                        ? Uni.createFrom().item(map(rows.iterator().next()))
                        : stored(scope, item).map(found -> {
                            throw new PlacementException("column " + targetColumnId + " is not on the board of item "
                                    + item.id());
                        }))
                .map(moved -> Change.of(moved, ItemEvents.moved(moved, scope.at()))));
    }

    /**
     * {@link #move(Item, UUID, String, String)} if the stored item is still at
     * {@code expectedVersion}. Fails with {@link ItemVersionConflictException} if it is at another
     * version, and writes nothing.
     */
    public Uni<Item> move(Item item, UUID targetColumnId, String newRank, long expectedVersion, String origin) {
        return log.writeToItem(item.id(), origin, scope -> requiringOwned(scope).connection()
                .preparedQuery("""
                        update item i set column_id = $1, rank = $2, version = i.version + 1, updated_at = now()
                          from board_column c
                         where i.id = $3 and i.workspace_id = $4 and i.version = $5
                           and c.id = $1 and c.board_id = i.board_id
                        returning\s""" + qualified("i"))
                .execute(Tuple.of(targetColumnId, newRank, item.id(), item.workspaceId(), expectedVersion))
                .chain(rows -> rows.rowCount() == 1
                        ? Uni.createFrom().item(map(rows.iterator().next()))
                        : stored(scope, item).map(found -> {
                            if (found.version() != expectedVersion) {
                                throw new ItemVersionConflictException(item.id(), expectedVersion, found.version());
                            }
                            throw new PlacementException("column " + targetColumnId + " is not on the board of item "
                                    + item.id());
                        }))
                .map(moved -> Change.of(moved, ItemEvents.moved(moved, scope.at()))));
    }

    /**
     * {@link #move(Item, UUID, String, long, String)} that also writes the item's open fields as
     * {@code fields} holds them, in the same statement: one version, one {@code item.moved} event,
     * which names the fields that changed beside the column and rank. A null {@code fields} is the
     * plain move.
     */
    public Uni<Item> move(Item item, UUID targetColumnId, String newRank, Map<String, Object> fields,
                          long expectedVersion, String origin) {
        if (fields == null) {
            return move(item, targetColumnId, newRank, expectedVersion, origin);
        }
        return log.writeToItem(item.id(), origin, scope -> requiringOwned(scope).connection()
                .preparedQuery("""
                        update item i set column_id = $1, rank = $2, fields = $6, version = i.version + 1,
                               updated_at = now()
                          from board_column c, item old
                         where i.id = $3 and i.workspace_id = $4 and i.version = $5
                           and c.id = $1 and c.board_id = i.board_id and old.id = i.id
                        returning\s""" + qualified("i") + ", old.fields as old_fields")
                .execute(Tuple.of(targetColumnId, newRank, item.id(), item.workspaceId(), expectedVersion,
                        new JsonObject(fields)))
                .chain(rows -> {
                    if (rows.rowCount() == 1) {
                        Row row = rows.iterator().next();
                        Item moved = map(row);
                        JsonObject old = row.getJsonObject("old_fields");
                        return Uni.createFrom().item(Change.of(moved, ItemEvents.movedWithFields(moved,
                                old == null ? Map.of() : old.getMap(), scope.at())));
                    }
                    return stored(scope, item).map(found -> {
                        if (found.version() != expectedVersion) {
                            throw new ItemVersionConflictException(item.id(), expectedVersion, found.version());
                        }
                        throw new PlacementException("column " + targetColumnId + " is not on the board of item "
                                + item.id());
                    });
                }));
    }

    /**
     * Assigns an item to a sprint, or returns it to the backlog if {@code sprintId} is
     * null. Mirrors {@link #move} for column moves: one row written regardless of scope.
     */
    public Uni<Item> moveToSprint(Item item, UUID sprintId) {
        return moveToSprint(item, sprintId, null);
    }

    /** {@link #moveToSprint(Item, UUID)}, appending {@code item.updated}. */
    public Uni<Item> moveToSprint(Item item, UUID sprintId, String origin) {
        return log.writeToItem(item.id(), origin, scope -> requiringOwned(scope).connection()
                .preparedQuery("""
                        update item set sprint_id = $1, version = version + 1, updated_at = now()
                         where id = $2 and workspace_id = $3
                        returning\s""" + SELECT_COLUMNS)
                .execute(Tuple.of(sprintId, item.id(), item.workspaceId()))
                .map(rows -> {
                    Item moved = single(rows, item);
                    return Change.of(moved, ItemEvents.sprintAssigned(moved, scope.at()));
                }));
    }

    /**
     * Puts the item in the sprint {@code sprintId}, or back in the backlog if it is null, if the
     * stored item is still at {@code expectedVersion}, and appends {@code item.updated}. A sprint
     * scopes the items of its own board and closes when it completes, so the sprint must be one of
     * the item's board that is not completed, and the item must not be in a completed sprint. Fails
     * with {@link ItemVersionConflictException} if the item is at another version and with
     * {@link PlacementException} if either sprint refuses it; writes nothing then. Putting an item
     * where it already is writes nothing either and returns the stored item.
     */
    public Uni<Item> moveToSprint(Item item, UUID sprintId, long expectedVersion, String origin) {
        return log.writeToItem(item.id(), origin, scope -> requiringOwned(scope).connection()
                .preparedQuery("""
                        update item i set sprint_id = $1, version = i.version + 1, updated_at = now()
                         where i.id = $2 and i.workspace_id = $3 and i.version = $4
                           and i.sprint_id is distinct from $1
                           and ($1::uuid is null or exists (select 1 from sprint s
                                                              where s.id = $1 and s.board_id = i.board_id
                                                                and s.status <> 'COMPLETED'))
                           and (i.sprint_id is null or exists (select 1 from sprint s
                                                                 where s.id = i.sprint_id and s.status <> 'COMPLETED'))
                        returning\s""" + qualified("i"))
                .execute(Tuple.of(sprintId, item.id(), item.workspaceId(), expectedVersion))
                .chain(rows -> {
                    if (rows.rowCount() == 1) {
                        Item moved = map(rows.iterator().next());
                        return Uni.createFrom().item(Change.of(moved, ItemEvents.sprintAssigned(moved, scope.at())));
                    }
                    return stored(scope, item).map(found -> {
                        if (found.version() != expectedVersion) {
                            throw new ItemVersionConflictException(item.id(), expectedVersion, found.version());
                        }
                        if (Objects.equals(found.sprintId(), sprintId)) {
                            return Change.of(found); // already there: nothing written, no event
                        }
                        throw new PlacementException("item " + item.id() + " cannot move from sprint "
                                + found.sprintId() + " to sprint " + sprintId);
                    });
                }));
    }

    /**
     * Writes the item's editable attributes, its {@code title} and open {@code fields}, as
     * {@code edited} holds them, if the stored item is still at {@code expectedVersion}, and
     * appends {@code item.updated} naming what changed against the row as it was. Column, rank
     * and sprint have their own writes.
     *
     * <p>Fails with {@link ItemVersionConflictException} if the stored version is another one
     * (someone changed the item since it was read), and writes nothing. An edit that changes
     * nothing writes nothing either: no version, no event; it returns the stored item.
     */
    public Uni<Item> edit(Item edited, long expectedVersion, String origin) {
        JsonObject fields = new JsonObject(edited.fields());
        return log.writeToItem(edited.id(), origin, scope -> requiringOwned(scope).connection()
                .preparedQuery("""
                        update item i
                           set title = $1, fields = $2, version = i.version + 1, updated_at = now()
                          from item old
                         where old.id = i.id and i.id = $3 and i.workspace_id = $4 and i.version = $5
                           and (i.title is distinct from $1 or i.fields is distinct from $2)
                        returning\s""" + qualified("i") + ", old.title as old_title, old.fields as old_fields")
                .execute(Tuple.of(edited.title(), fields, edited.id(), edited.workspaceId(), expectedVersion))
                .chain(rows -> {
                    if (rows.rowCount() == 1) {
                        Row row = rows.iterator().next();
                        Item saved = map(row);
                        JsonObject oldFields = row.getJsonObject("old_fields");
                        return Uni.createFrom().item(Change.of(saved, ItemEvents.edited(saved, row.getString("old_title"),
                                oldFields == null ? Map.of() : oldFields.getMap(), scope.at())));
                    }
                    return stored(scope, edited).map(current -> {
                        if (current.version() != expectedVersion) {
                            throw new ItemVersionConflictException(edited.id(), expectedVersion, current.version());
                        }
                        return Change.of(current); // nothing changed: nothing written, no event
                    });
                }));
    }

    /**
     * Deletes the item and appends {@code item.deleted}, a tombstone carrying the version
     * the deletion takes the item to, one above its last.
     */
    public Uni<Void> delete(Item item, String origin) {
        return log.writeToItem(item.id(), origin, scope -> requiringOwned(scope).connection()
                .preparedQuery("delete from item where id = $1 and workspace_id = $2 returning key, version")
                .execute(Tuple.of(item.id(), item.workspaceId()))
                .map(rows -> {
                    if (rows.rowCount() == 0) {
                        throw new ItemNotFoundException(item.workspaceId(), item.id());
                    }
                    return tombstone(item, rows.iterator().next());
                }));
    }

    /**
     * {@link #delete(Item, String)} if the stored item is still at {@code expectedVersion}. Fails
     * with {@link ItemVersionConflictException} if it is at another version, and deletes nothing.
     */
    public Uni<Void> delete(Item item, long expectedVersion, String origin) {
        return log.writeToItem(item.id(), origin, scope -> requiringOwned(scope).connection()
                .preparedQuery("""
                        delete from item where id = $1 and workspace_id = $2 and version = $3 returning key, version
                        """)
                .execute(Tuple.of(item.id(), item.workspaceId(), expectedVersion))
                .chain(rows -> rows.rowCount() == 1
                        ? Uni.createFrom().item(tombstone(item, rows.iterator().next()))
                        : stored(scope, item).map(found -> {
                            throw new ItemVersionConflictException(item.id(), expectedVersion, found.version());
                        })));
    }

    private static Change<Void> tombstone(Item item, Row deleted) {
        return Change.of(null, ItemEvents.deleted(item.id(), deleted.getString("key"), deleted.getLong("version") + 1));
    }

    private static WorkspaceEventLog.Scope requiringOwned(WorkspaceEventLog.Scope scope) {
        requireOwned(scope);
        return scope;
    }

    /**
     * The workspace's items and the {@code <epoch>.<seq>} they are current to, read in one
     * statement: the same database snapshot answers both, so the cursor names exactly the
     * events the items reflect. Empty if the workspace does not exist.
     */
    public Uni<Optional<WorkspaceSnapshot>> snapshot(UUID workspaceId) {
        return pool.preparedQuery("""
                        select w.event_seq, w.stream_epoch,
                               i.id, i.workspace_id, i.board_id, i.column_id, i.key, i.title, i.rank,
                               i.fields, i.sprint_id, i.version
                          from workspace w
                          left join item i on i.workspace_id = w.id
                         where w.id = $1
                         order by i.id
                        """)
                .execute(Tuple.of(workspaceId))
                .map(rows -> {
                    if (rows.rowCount() == 0) {
                        return Optional.<WorkspaceSnapshot>empty();
                    }
                    StreamCursor cursor = null;
                    List<Item> out = new ArrayList<>(rows.size());
                    for (Row row : rows) {
                        cursor = new StreamCursor(row.getUUID("stream_epoch"), row.getLong("event_seq"));
                        if (row.getUUID("id") != null) { // left join: an empty workspace yields one null row
                            out.add(map(row));
                        }
                    }
                    return Optional.of(new WorkspaceSnapshot(workspaceId, cursor, out));
                });
    }

    /** The one row an item write returns, or {@link ItemNotFoundException} if it matched none. */
    private static Item single(RowSet<Row> rows, Item target) {
        if (rows.rowCount() == 0) {
            throw new ItemNotFoundException(target.workspaceId(), target.id());
        }
        return map(rows.iterator().next());
    }

    /**
     * The stored item a write matched no row for, read in the write's transaction to say why;
     * {@link ItemNotFoundException} if it is not in the caller's workspace. Only failure and
     * no-op paths pay for this read.
     */
    private static Uni<Item> stored(WorkspaceEventLog.Scope scope, Item target) {
        return scope.connection()
                .preparedQuery("select " + SELECT_COLUMNS + " from item where id = $1 and workspace_id = $2")
                .execute(Tuple.of(target.id(), target.workspaceId()))
                .map(rows -> single(rows, target));
    }

    private static String qualified(String alias) {
        return alias + "." + SELECT_COLUMNS.replace(", ", ", " + alias + ".");
    }

    /**
     * Items in a board's backlog ({@code sprintId} null) or in a specific sprint's
     * scope — the "backlog scope distinct from sprint scope" read path. {@code is not
     * distinct from} rather than {@code =} so the backlog (null) case matches.
     */
    public Uni<List<Item>> findByBoardScope(UUID boardId, UUID sprintId) {
        return pool.preparedQuery("select " + SELECT_COLUMNS + """
                          from item
                         where board_id = $1 and sprint_id is not distinct from $2
                         order by rank
                        """)
                .execute(Tuple.of(boardId, sprintId))
                .map(ItemRepository::mapAll);
    }

    /**
     * A page of a workspace's items with their board and column keys, newest first: by id, which is
     * time-ordered, so the primary key serves the order. {@code boardId} and {@code columnKey}
     * narrow it when not null; {@code before} continues after the last item of the previous page.
     */
    public Uni<List<PlacedItem>> pageNewestFirst(UUID workspaceId, UUID boardId, String columnKey, UUID before,
                                                 int limit) {
        return pageNewestFirst(workspaceId, boardId, columnKey, null, before, limit);
    }

    /** {@link #pageNewestFirst(UUID, UUID, String, UUID, int)} narrowed to the items of the sprint with this key. */
    public Uni<List<PlacedItem>> pageNewestFirst(UUID workspaceId, UUID boardId, String columnKey, String sprintKey,
                                                 UUID before, int limit) {
        return pool.preparedQuery("select " + qualified("i") + PLACED_KEYS + """
                          from item i
                          join board b on b.id = i.board_id
                          join board_column c on c.id = i.column_id
                          left join sprint sp on sp.id = i.sprint_id
                         where i.workspace_id = $1
                           and ($2::uuid is null or i.board_id = $2)
                           and ($3::text is null or c.key = $3)
                           and ($4::uuid is null or i.id < $4)
                           and ($5::text is null or exists (
                                select 1 from sprint s where s.id = i.sprint_id and s.key = $5))
                         order by i.id desc
                         limit $6
                        """)
                .execute(Tuple.of(workspaceId, boardId, columnKey, before, sprintKey, limit))
                .map(rows -> {
                    List<PlacedItem> out = new ArrayList<>(rows.size());
                    rows.forEach(row -> out.add(placed(row)));
                    return List.copyOf(out);
                });
    }

    private static final String PLACED_KEYS = ", b.key as board_key, c.key as column_key, sp.key as sprint_key\n";

    private static PlacedItem placed(Row row) {
        return new PlacedItem(map(row), row.getString("board_key"), row.getString("column_key"),
                row.getString("sprint_key"));
    }

    /** Items whose open field set contains the given fragment (a GIN containment hit). */
    public Uni<List<Item>> findByFieldsContaining(UUID workspaceId, Map<String, Object> fragment) {
        return pool.preparedQuery("select " + SELECT_COLUMNS + """
                          from item
                         where workspace_id = $1 and fields @> $2
                         order by id
                        """)
                .execute(Tuple.of(workspaceId, new JsonObject(fragment)))
                .map(ItemRepository::mapAll);
    }

    static List<Item> mapAll(RowSet<Row> rows) {
        List<Item> out = new ArrayList<>(rows.size());
        rows.forEach(row -> out.add(map(row)));
        return List.copyOf(out);
    }

    static Item map(Row row) {
        JsonObject fields = row.getJsonObject("fields");
        return new Item(
                row.getUUID("id"),
                row.getUUID("workspace_id"),
                row.getUUID("board_id"),
                row.getUUID("column_id"),
                row.getString("key"),
                row.getString("title"),
                row.getString("rank"),
                fields == null ? Map.of() : fields.getMap(),
                row.getUUID("sprint_id"),
                row.getLong("version"));
    }
}
