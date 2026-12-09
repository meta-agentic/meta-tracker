package io.vectis.persistence;

import io.smallrye.mutiny.Uni;
import io.vectis.domain.Sprint;
import io.vectis.domain.SprintStatus;
import io.vectis.domain.TimeOrderedId;
import io.vectis.persistence.WorkspaceEventLog.Change;
import io.vertx.mutiny.sqlclient.Pool;
import io.vertx.mutiny.sqlclient.Row;
import io.vertx.mutiny.sqlclient.RowSet;
import io.vertx.mutiny.sqlclient.SqlConnection;
import io.vertx.mutiny.sqlclient.Tuple;
import io.vertx.pgclient.PgException;
import jakarta.enterprise.context.ApplicationScoped;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Stream;

/** Non-blocking reads and writes for {@link Sprint}. */
@ApplicationScoped
public class SprintRepository {

    private static final String SINGLE_ACTIVE_CONSTRAINT = "sprint_board_single_active_idx";

    /**
     * The columns a {@link Sprint} is read from. A row that left FUTURE without the instant it was
     * started or completed at (one a seed or a hand-written insert left) reads as started or
     * completed when it was created, which keeps it a valid {@link Sprint}.
     */
    private static final String SPRINT_COLUMNS = "id, board_id, key, name, status,"
            + " coalesce(started_at, case when status <> 'FUTURE' then created_at end) as started_at,"
            + " coalesce(completed_at, case when status = 'COMPLETED' then created_at end) as completed_at";

    /** The columns a write reads back for its event: {@link #SPRINT_COLUMNS} and the planning values. */
    private static final String STORED_COLUMNS = SPRINT_COLUMNS + ", goal, start_date, end_date, closed_date";

    /**
     * Draws the workspace's next sprint number under the workspace lock, stepping past the highest
     * number a sprint of its boards holds, as an item's draw does.
     */
    private static final String DRAW_KEY = """
            update workspace w
               set sprint_seq = greatest(w.sprint_seq, coalesce((select max(sprint_key_number(s.key, w.key))
                                                                   from sprint s
                                                                  where s.workspace_id = w.id), 0)) + 1
             where w.id = $1
            returning w.key, w.sprint_seq
            """;

    private static final String INSERT = """
            insert into sprint (id, board_id, key, name, status, started_at, completed_at, goal, start_date, end_date,
                                workspace_id)
            values ($1, $2, $3, coalesce($4, $3), $5, $6, $7, $8, $9, $10, $11)
            returning\s""" + STORED_COLUMNS;

    /** Moves a completed sprint's items, returning them in PostgreSQL's uuid order, which is the event order. */
    private static final String MOVE_ITEMS = "with moved as ("
            + " update item set sprint_id = $1, version = version + 1, updated_at = now()"
            + " where id = any($2) and workspace_id = $3 and board_id = $4"
            + " returning " + ItemRepository.SELECT_COLUMNS
            + ") select * from moved order by id";

    /**
     * Upserts imported sprints on {@code (workspace_id, key)}; a row is written only if something it holds
     * differs, and only if an import brought it: a sprint made in Vectis is never overwritten. The timestamps a
     * sprint outside an import takes when started or completed are the source's dates here.
     */
    private static final String UPSERT_IMPORTED = """
            insert into sprint (id, board_id, workspace_id, imported, key, name, status, started_at, completed_at,
                                start_date, end_date, closed_date, goal)
            select x.id, $1, $11, true, x.key, x.key, x.status, x.started_at::timestamptz,
                   x.completed_at::timestamptz, x.start_date::date, x.end_date::date, x.closed_date::date, x.goal
              from unnest($2::uuid[], $3::text[], $4::text[], $5::text[], $6::text[], $7::text[], $8::text[],
                          $9::text[], $10::text[])
                   as x (id, key, status, started_at, completed_at, start_date, end_date, closed_date, goal)
            on conflict (workspace_id, key) do update
               set status = excluded.status, started_at = excluded.started_at, completed_at = excluded.completed_at,
                   start_date = excluded.start_date, end_date = excluded.end_date,
                   closed_date = excluded.closed_date, goal = excluded.goal
             where sprint.imported
               and (sprint.status, sprint.started_at, sprint.completed_at, sprint.start_date, sprint.end_date,
                    sprint.closed_date, sprint.goal)
                   is distinct from (excluded.status, excluded.started_at, excluded.completed_at,
                                     excluded.start_date, excluded.end_date, excluded.closed_date, excluded.goal)
            returning (xmax = 0) as created
            """;

    private final Pool pool;
    private final WorkspaceEventLog log;

    public SprintRepository(Pool pool, WorkspaceEventLog log) {
        this.pool = pool;
        this.log = log;
    }

    public Uni<Sprint> insert(Sprint sprint) {
        return insert(sprint, null);
    }

    /**
     * Stores {@code sprint}, which has no key yet, with the next key of its board's workspace,
     * {@code <workspace key>-S<n>}, and appends {@code sprint.created}; answers it as stored, with
     * its key. Fails with {@link SourceBoundWorkspaceException} if the workspace is bound to a
     * backlog source, and draws no number then.
     */
    public Uni<Sprint> insert(Sprint sprint, String origin) {
        if (sprint.key() != null) {
            return Uni.createFrom().failure(new IllegalArgumentException(
                    "a sprint's key is minted when it is stored; got " + sprint.key()));
        }
        return log.writeToBoard(sprint.boardId(), origin, scope -> mint(scope.owned(), sprint.id(), sprint.boardId(),
                sprint.name(), sprint.status(), sprint.startedAt(), sprint.completedAt(), null, null, null))
                .map(SprintEvents.Stored::sprint);
    }

    /**
     * Creates a FUTURE sprint from {@code draft} with the next key of its workspace, as
     * {@link #insert(Sprint, String)} does; a draft without a name is named by its key. Fails with
     * {@link PlacementException} if the board is not in the draft's workspace, and with
     * {@link SourceBoundWorkspaceException} if the workspace is bound to a backlog source; neither
     * draws a number.
     */
    public Uni<Sprint> create(NewSprint draft, String origin) {
        return log.writeToBoard(draft.boardId(), origin, scope -> {
            if (!scope.owned().workspaceId().equals(draft.workspaceId())) {
                throw new PlacementException("board " + draft.boardId() + " is in workspace " + scope.workspaceId()
                        + ", not " + draft.workspaceId());
            }
            return mint(scope, TimeOrderedId.next(), draft.boardId(), draft.name(), SprintStatus.FUTURE, null, null,
                    draft.goal(), draft.start(), draft.end());
        }).map(SprintEvents.Stored::sprint);
    }

    private static Uni<Change<SprintEvents.Stored>> mint(WorkspaceEventLog.Scope scope, UUID id, UUID boardId,
            String name,
            SprintStatus status, Instant startedAt, Instant completedAt, String goal, LocalDate start, LocalDate end) {
        var conn = scope.connection();
        return conn.preparedQuery(DRAW_KEY).execute(Tuple.of(scope.workspaceId()))
                .map(rows -> rows.iterator().next())
                .chain(drawn -> conn.preparedQuery(INSERT).execute(Tuple.from(new Object[] {
                    id, boardId, drawn.getString("key") + "-S" + drawn.getLong("sprint_seq"), name, status.name(),
                    toOffset(startedAt), toOffset(completedAt), goal, start, end, scope.workspaceId()})))
                .map(rows -> {
                    SprintEvents.Stored saved = stored(rows.iterator().next());
                    return Change.of(saved, SprintEvents.created(saved));
                });
    }

    /**
     * Writes the sprints of an import into one board, creating those the workspace does not hold and
     * updating those that differ, so running it again with the same sprints writes nothing. A key a
     * sprint made in Vectis holds is skipped and reported, never written: the import updates only
     * the sprints it brought. The board's single ACTIVE sprint is respected by writing every sprint
     * that is not ACTIVE first, so one that stops being active is out of the way when its successor
     * starts; more than one ACTIVE sprint in a call is an {@link IllegalArgumentException}, as is a
     * key named twice. Appends no event.
     */
    public Uni<SprintImportResult> upsertImported(UUID boardId, List<ImportedSprint> sprints, String origin) {
        if (sprints.stream().map(ImportedSprint::key).distinct().count() != sprints.size()
                || sprints.stream().filter(s -> s.status() == SprintStatus.ACTIVE).count() > 1) {
            return Uni.createFrom().failure(new IllegalArgumentException(
                    "an import names a sprint key twice or more than one active sprint"));
        }
        return log.writeToBoard(boardId, origin, scope -> {
            var conn = scope.connection();
            return conn.preparedQuery("""
                            select key from sprint where workspace_id = $1 and key = any($2::text[]) and not imported
                             order by key
                            """)
                    .execute(Tuple.of(scope.workspaceId(), sprints.stream().map(ImportedSprint::key)
                            .toArray(String[]::new)))
                    .chain(rows -> {
                        List<String> skipped = new ArrayList<>(rows.size());
                        rows.forEach(row -> skipped.add(row.getString("key")));
                        var written = sprints.stream().filter(s -> !skipped.contains(s.key())).toList();
                        var inactive = written.stream().filter(s -> s.status() != SprintStatus.ACTIVE).toList();
                        var active = written.stream().filter(s -> s.status() == SprintStatus.ACTIVE).toList();
                        return upsertImported(conn, boardId, scope.workspaceId(), inactive)
                                .chain(first -> upsertImported(conn, boardId, scope.workspaceId(), active)
                                        .map(second -> new SprintImportResult(
                                                first.created() + second.created(), first.updated() + second.updated(),
                                                written.size() - first.created() - second.created() - first.updated()
                                                        - second.updated(), skipped)));
                    })
                    .map(result -> Change.of(result));
        });
    }

    /**
     * Completes the board's ACTIVE sprints other than the one with {@code keepKey}, which an import is
     * about to make active, and that the import does not itself name (it writes those in order), so the
     * single-active index cannot refuse it. Returns the key of each. Appends no event, as no import
     * write does.
     */
    public Uni<List<String>> demoteActiveExcept(UUID boardId, String keepKey, List<String> importedKeys, String origin) {
        return log.writeToBoard(boardId, origin, scope -> scope.connection().preparedQuery("""
                        update sprint set status = 'COMPLETED', completed_at = coalesce(completed_at, now())
                         where board_id = $1 and status = 'ACTIVE' and key is distinct from $2
                           and key <> all($3::text[])
                        returning key as label
                        """)
                .execute(Tuple.of(boardId, keepKey, importedKeys.toArray(String[]::new)))
                .map(rows -> {
                    List<String> labels = new ArrayList<>();
                    rows.forEach(row -> labels.add(row.getString("label")));
                    return Change.of(List.copyOf(labels));
                }));
    }

    private static Uni<ImportResult> upsertImported(SqlConnection conn, UUID boardId, UUID workspaceId,
                                                    List<ImportedSprint> sprints) {
        if (sprints.isEmpty()) {
            return Uni.createFrom().item(new ImportResult(0, 0, 0));
        }
        int n = sprints.size();
        UUID[] ids = new UUID[n];
        String[][] columns = new String[8][n];
        for (int i = 0; i < n; i++) {
            ImportedSprint s = sprints.get(i);
            LocalDate first = firstOf(s.start(), s.end(), s.closed());
            LocalDate last = firstOf(s.closed(), s.end(), s.start());
            ids[i] = TimeOrderedId.next();
            columns[0][i] = s.key();
            columns[1][i] = s.status().name();
            columns[2][i] = s.status() == SprintStatus.FUTURE ? null : first + "T00:00:00Z";
            columns[3][i] = s.status() == SprintStatus.COMPLETED ? last + "T00:00:00Z" : null;
            columns[4][i] = s.start() == null ? null : s.start().toString();
            columns[5][i] = s.end() == null ? null : s.end().toString();
            columns[6][i] = s.closed() == null ? null : s.closed().toString();
            columns[7][i] = s.goal();
        }
        return conn.preparedQuery(UPSERT_IMPORTED)
                .execute(Tuple.from(new Object[] {boardId, ids, columns[0], columns[1], columns[2], columns[3],
                    columns[4], columns[5], columns[6], columns[7], workspaceId}))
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
                    return new ImportResult(created, updated, 0);
                });
    }

    /** The first date given, or the epoch for a sprint the source dates not at all. */
    private static LocalDate firstOf(LocalDate... dates) {
        for (LocalDate date : dates) {
            if (date != null) {
                return date;
            }
        }
        return LocalDate.EPOCH;
    }

    /**
     * The sprints of a workspace's boards, oldest first, with the story points they hold and
     * those of their items in the {@code done} column.
     */
    public Uni<List<SprintSummary>> summariesByWorkspace(UUID workspaceId) {
        return summaries(workspaceId, null);
    }

    /** The sprint with this key among the workspace's, as {@link #summariesByWorkspace} reads it, or empty. */
    public Uni<Optional<SprintSummary>> findSummary(UUID workspaceId, String key) {
        Objects.requireNonNull(key, "key");
        return summaries(workspaceId, key).map(found -> found.stream().findFirst());
    }

    private Uni<List<SprintSummary>> summaries(UUID workspaceId, String key) {
        return pool.preparedQuery("""
                        select s.key, s.name, s.status, s.start_date, s.end_date, s.closed_date, s.goal,
                               coalesce(sum((i.fields ->> 'storyPoints')::double precision), 0) as committed,
                               coalesce(sum((i.fields ->> 'storyPoints')::double precision) filter (where c.key = 'done'), 0)
                                   as done
                          from sprint s
                          join board b on b.id = s.board_id
                          left join item i on i.sprint_id = s.id
                          left join board_column c on c.id = i.column_id
                         where b.workspace_id = $1 and ($2::text is null or s.key = $2)
                         group by s.id
                         order by coalesce(s.start_date, s.end_date) nulls last, length(s.key), s.key
                        """)
                .execute(Tuple.of(workspaceId, key))
                .map(rows -> {
                    List<SprintSummary> out = new ArrayList<>(rows.size());
                    rows.forEach(row -> out.add(new SprintSummary(row.getString("key"), row.getString("name"),
                            SprintStatus.valueOf(row.getString("status")), row.getLocalDate("start_date"),
                            row.getLocalDate("end_date"), row.getLocalDate("closed_date"), row.getString("goal"),
                            row.getDouble("committed"), row.getDouble("done"))));
                    return List.copyOf(out);
                });
    }

    public Uni<Optional<Sprint>> findById(UUID id) {
        return pool.preparedQuery("select " + SPRINT_COLUMNS + " from sprint where id = $1")
                .execute(Tuple.of(id))
                .map(SprintRepository::first);
    }

    /** The sprint with this key on one of the workspace's boards, or empty. */
    public Uni<Optional<Sprint>> findByKey(UUID workspaceId, String key) {
        return pool.preparedQuery("select " + SPRINT_COLUMNS + """
                          from sprint
                         where workspace_id = $1 and key = $2
                        """)
                .execute(Tuple.of(workspaceId, key))
                .map(SprintRepository::first);
    }

    /** The board's open sprint, if it has one: the one ACTIVE sprint the board may hold. */
    public Uni<Optional<Sprint>> findActive(UUID boardId) {
        return pool.preparedQuery("select " + SPRINT_COLUMNS + " from sprint where board_id = $1 and status = 'ACTIVE'")
                .execute(Tuple.of(boardId))
                .map(SprintRepository::first);
    }

    public Uni<List<Sprint>> listByBoard(UUID boardId) {
        return pool.preparedQuery("select " + SPRINT_COLUMNS + """
                          from sprint
                         where board_id = $1
                         order by id
                        """)
                .execute(Tuple.of(boardId))
                .map(rows -> {
                    List<Sprint> out = new ArrayList<>(rows.size());
                    rows.forEach(row -> out.add(map(row)));
                    return List.copyOf(out);
                });
    }

    /**
     * Persists a FUTURE→ACTIVE transition. Under the workspace lock every sprint write holds, the
     * stored sprint must still be FUTURE, or the start fails with
     * {@link IllegalSprintTransitionException} naming the state it is in, and its board must have
     * no ACTIVE sprint, or it fails with {@link ActiveSprintConflictException} naming that one.
     * {@code sprint_board_single_active_idx}, a partial unique index, backs the second check for a
     * writer that does not take the lock; its violation surfaces as the same exception.
     *
     * <p>The {@code where status = 'FUTURE'} clause of the update is a further guard: {@code
     * sprint.start()} only validates the caller's own in-memory copy, so without it a stale object
     * would silently re-write the row. A sprint that has no planned start day takes the day it is
     * started.
     */
    public Uni<Sprint> start(Sprint sprint) {
        return start(sprint, null);
    }

    /**
     * {@link #start(Sprint)} through the workspace's event log, appending {@code sprint.started};
     * answers the sprint as stored. Fails with {@link SourceBoundWorkspaceException} if the
     * workspace is bound to a backlog source.
     */
    public Uni<Sprint> start(Sprint sprint, String origin) {
        return log.writeToBoard(sprint.boardId(), origin, scope -> {
            var conn = scope.owned().connection();
            return conn.preparedQuery("""
                            select s.status,
                                   (select a.key from sprint a
                                     where a.board_id = s.board_id and a.status = 'ACTIVE' and a.id <> s.id) as active
                              from sprint s
                             where s.id = $1 and s.board_id = $2
                            """)
                    .execute(Tuple.of(sprint.id(), sprint.boardId()))
                    .chain(found -> {
                        Optional<Row> row = found.rowCount() == 0 ? Optional.empty()
                                : Optional.of(found.iterator().next());
                        SprintStatus actual = row.map(r -> SprintStatus.valueOf(r.getString("status"))).orElse(null);
                        if (actual != SprintStatus.FUTURE) {
                            throw new IllegalSprintTransitionException(sprint.label(), SprintStatus.FUTURE,
                                    sprint.status(), actual);
                        }
                        String active = row.orElseThrow().getString("active");
                        if (active != null) {
                            throw new ActiveSprintConflictException(sprint.boardId(), active);
                        }
                        return conn.preparedQuery("""
                                        update sprint
                                           set status = $1, started_at = $2,
                                               start_date = coalesce(start_date, ($2::timestamptz at time zone 'UTC')::date)
                                         where id = $3 and board_id = $4 and status = 'FUTURE'
                                        returning\s""" + STORED_COLUMNS)
                                .execute(Tuple.of(sprint.status().name(), toOffset(sprint.startedAt()), sprint.id(),
                                        sprint.boardId()));
                    })
                    .map(rows -> {
                        if (rows.rowCount() == 0) {
                            throw new IllegalSprintTransitionException(sprint.label(), SprintStatus.FUTURE,
                                    sprint.status(), null);
                        }
                        SprintEvents.Stored started = stored(rows.iterator().next());
                        return Change.of(started, SprintEvents.started(started));
                    });
        })
                .map(SprintEvents.Stored::sprint)
                .onFailure(this::isSingleActiveViolation)
                .transform(failure -> new ActiveSprintConflictException(sprint.boardId(), failure));
    }

    private boolean isSingleActiveViolation(Throwable failure) {
        return failure instanceof PgException pg && SINGLE_ACTIVE_CONSTRAINT.equals(pg.getConstraint());
    }

    public Uni<Sprint> complete(Sprint sprint, List<UUID> itemIdsToMove, UUID destinationSprintId) {
        return complete(sprint, itemIdsToMove, destinationSprintId, null);
    }

    /**
     * Persists an ACTIVE→COMPLETED transition, appending {@code sprint.completed}, and, in the same
     * transaction, moves the given item ids to their destination — a sprint, or the backlog if
     * {@code destinationSprintId} is null. Which items are "unfinished" is not this method's
     * decision: {@link Sprint#complete()} deliberately has no notion of done, since that belongs
     * to the workflow engine. The caller supplies the exact set, or lets
     * {@link #completeLeaving} pick it under the lock.
     *
     * <p>The {@code where status = 'ACTIVE'} clause guards the same gap as {@link #start}:
     * {@code sprint.complete()} only validates the caller's own in-memory copy, so without
     * this a stale or already-completed sprint would silently re-write (and re-stamp
     * {@code completed_at} on, or move items out from under) the row. A zero rowcount
     * fails the whole transaction with {@link IllegalSprintTransitionException}, naming the state
     * the row is in, before any item move is attempted — nothing is left half-applied. A sprint that has no
     * {@code closed_date} yet takes the day it is completed.
     *
     * <p>The transaction goes through {@link WorkspaceEventLog#writeToBoard} on the sprint's board,
     * whose workspace is resolved under the lock: {@code sprint.completed} comes first, then each
     * moved item gets its {@code version} raised and one {@code item.updated} event, in item id
     * order. Only items of that board move; an id from another board is left alone, as an unknown
     * id always was, because a sprint scopes the items of its own board. The destination must be a
     * sprint of the same board that is not completed, or the whole completion fails with
     * {@link PlacementException}. A workspace bound to a backlog source fails it with
     * {@link SourceBoundWorkspaceException}.
     */
    public Uni<Sprint> complete(
            Sprint sprint, List<UUID> itemIdsToMove, UUID destinationSprintId, String origin) {
        return complete(sprint, scope -> Uni.createFrom().item(itemIdsToMove), destinationSprintId, origin);
    }

    /**
     * {@link #complete(Sprint, List, UUID, String)}, moving every item of the sprint that is not in
     * one of {@code finishedColumnIds}: the items still unfinished, read under the workspace lock, so
     * that an item a concurrent write finishes is not moved out after all.
     */
    public Uni<Sprint> completeLeaving(
            Sprint sprint, List<UUID> finishedColumnIds, UUID destinationSprintId, String origin) {
        return complete(sprint, scope -> scope.connection().preparedQuery("""
                        select id from item
                         where sprint_id = $1 and board_id = $2 and column_id <> all($3::uuid[])
                         order by id
                        """)
                .execute(Tuple.of(sprint.id(), sprint.boardId(), finishedColumnIds.toArray(UUID[]::new)))
                .map(rows -> {
                    List<UUID> ids = new ArrayList<>(rows.size());
                    rows.forEach(row -> ids.add(row.getUUID("id")));
                    return List.copyOf(ids);
                }), destinationSprintId, origin);
    }

    private Uni<Sprint> complete(Sprint sprint, Function<WorkspaceEventLog.Scope, Uni<List<UUID>>> toMove,
            UUID destinationSprintId, String origin) {
        return log.writeToBoard(sprint.boardId(), origin, scope -> {
            var conn = scope.owned().connection();
            return conn.preparedQuery("""
                            update sprint
                               set status = $1, completed_at = $2,
                                   closed_date = coalesce(closed_date, ($2::timestamptz at time zone 'UTC')::date)
                             where id = $3 and board_id = $4 and status = 'ACTIVE'
                            returning\s""" + STORED_COLUMNS)
                    .execute(Tuple.of(
                            sprint.status().name(), toOffset(sprint.completedAt()), sprint.id(), sprint.boardId()))
                    .chain(rows -> {
                        if (rows.rowCount() == 0) {
                            return conn.preparedQuery("select status from sprint where id = $1")
                                    .execute(Tuple.of(sprint.id()))
                                    .<Change<SprintEvents.Stored>>map(found -> {
                                        throw new IllegalSprintTransitionException(sprint.label(), SprintStatus.ACTIVE,
                                                sprint.status(), found.rowCount() == 0 ? null
                                                        : SprintStatus.valueOf(found.iterator().next().getString("status")));
                                    });
                        }
                        SprintEvents.Stored completed = stored(rows.iterator().next());
                        return toMove.apply(scope).chain(ids -> move(scope, completed, ids, destinationSprintId));
                    });
        }).map(SprintEvents.Stored::sprint);
    }

    /** Moves {@code ids} to the destination, after {@code sprint.completed}. */
    private static Uni<Change<SprintEvents.Stored>> move(WorkspaceEventLog.Scope scope, SprintEvents.Stored completed,
            List<UUID> ids, UUID destinationSprintId) {
        var conn = scope.connection();
        if (ids.isEmpty()) {
            return Uni.createFrom().item(Change.of(completed, SprintEvents.completed(completed)));
        }
        UUID boardId = completed.sprint().boardId();
        return checkDestination(conn, boardId, destinationSprintId)
                .chain(() -> conn.preparedQuery(MOVE_ITEMS)
                        .execute(Tuple.of(destinationSprintId, ids.toArray(UUID[]::new), scope.workspaceId(),
                                boardId)))
                .map(moved -> new Change<>(completed, Stream.concat(
                        Stream.of(SprintEvents.completed(completed)),
                        ItemRepository.mapAll(moved).stream().map(item -> ItemEvents.sprintAssigned(item, scope.at())))
                        .toList()));
    }

    /** The backlog (null), or a sprint of the same board that is still open. */
    private static Uni<Void> checkDestination(SqlConnection conn, UUID boardId, UUID destinationSprintId) {
        if (destinationSprintId == null) {
            return Uni.createFrom().voidItem();
        }
        return conn.preparedQuery("select 1 from sprint where id = $1 and board_id = $2 and status <> 'COMPLETED'")
                .execute(Tuple.of(destinationSprintId, boardId))
                .invoke(rows -> {
                    if (rows.rowCount() == 0) {
                        throw new PlacementException("sprint " + destinationSprintId
                                + " is not an open sprint of board " + boardId);
                    }
                })
                .replaceWithVoid();
    }

    private static OffsetDateTime toOffset(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }

    private static Optional<Sprint> first(RowSet<Row> rows) {
        return rows.rowCount() == 0 ? Optional.empty() : Optional.of(map(rows.iterator().next()));
    }

    private static SprintEvents.Stored stored(Row row) {
        return new SprintEvents.Stored(map(row), row.getString("goal"), row.getLocalDate("start_date"),
                row.getLocalDate("end_date"), row.getLocalDate("closed_date"));
    }

    private static Sprint map(Row row) {
        OffsetDateTime startedAt = row.getOffsetDateTime("started_at");
        OffsetDateTime completedAt = row.getOffsetDateTime("completed_at");
        return new Sprint(
                row.getUUID("id"),
                row.getUUID("board_id"),
                row.getString("key"),
                row.getString("name"),
                SprintStatus.valueOf(row.getString("status")),
                startedAt == null ? null : startedAt.toInstant(),
                completedAt == null ? null : completedAt.toInstant());
    }
}
