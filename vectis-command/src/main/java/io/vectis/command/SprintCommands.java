// SPDX-License-Identifier: Apache-2.0
package io.vectis.command;

import io.smallrye.mutiny.Uni;
import io.vectis.domain.BoardColumn;
import io.vectis.domain.Sprint;
import io.vectis.domain.SprintStatus;
import io.vectis.domain.template.Violation;
import io.vectis.persistence.ActiveSprintConflictException;
import io.vectis.persistence.BoardRepository;
import io.vectis.persistence.IllegalSprintTransitionException;
import io.vectis.persistence.ItemNotFoundException;
import io.vectis.persistence.ItemRepository;
import io.vectis.persistence.ItemVersionConflictException;
import io.vectis.persistence.KeyedBoard;
import io.vectis.persistence.NewSprint;
import io.vectis.persistence.PlacedItem;
import io.vectis.persistence.PlacementException;
import io.vectis.persistence.SourceBoundWorkspaceException;
import io.vectis.persistence.SprintRepository;
import io.vectis.persistence.SprintSummary;
import io.vectis.persistence.TemplateChains;
import io.vectis.persistence.WorkspaceRepository;
import io.vectis.persistence.WorkspaceSummary;
import jakarta.enterprise.context.ApplicationScoped;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/**
 * Creates, starts and completes sprints and changes their scope: the one way any channel changes a
 * sprint (ADR-VEC-04 D8), beside {@link ItemCommands}. A sprint is found by its key among the
 * sprints of the workspace the command names, so a command cannot reach another workspace's.
 *
 * <p>A command is checked in this order, and the first refusal is the answer: the workspace exists
 * ({@link UnknownKeyException}); it is not bound to a backlog source ({@link ReadOnlyWorkspaceException}),
 * which every sprint write refuses as an item write does (ADR-VEC-04 D3, D4); a scope change names
 * the item's version ({@link VersionRequiredException}); the sprint and the item exist
 * ({@link UnknownKeyException}); the item is still at that version ({@link StaleVersionException});
 * the values keep the rules ({@link CommandRejectedException}); the sprint's state allows it
 * ({@link IllegalSprintTransitionException}, {@link ActiveSprintConflictException},
 * {@link SprintScopeException}). The write checks the binding, the state and the version again
 * under the workspace lock, so a change that lands between the check and the write is refused the
 * same way.
 *
 * <p>Each write appends its events in its own transaction, tagged with the command's
 * {@code origin}: {@code sprint.created}, {@code sprint.started}, {@code sprint.completed} followed
 * by one {@code item.updated} per item the completion moves, and {@code item.updated} for a scope
 * change.
 */
@ApplicationScoped
public class SprintCommands {

    private final WorkspaceRepository workspaces;
    private final BoardRepository boards;
    private final SprintRepository sprints;
    private final ItemRepository items;
    private final TemplateChains chains;

    public SprintCommands(WorkspaceRepository workspaces, BoardRepository boards, SprintRepository sprints,
                          ItemRepository items, TemplateChains chains) {
        this.workspaces = workspaces;
        this.boards = boards;
        this.sprints = sprints;
        this.items = items;
        this.chains = chains;
    }

    /** Creates a planned sprint with the next key of the workspace and answers it as written. */
    public Uni<SprintSummary> create(CreateSprint command) {
        return writable(command.workspace())
                .chain(ws -> boards.findByWorkspace(ws.id()).chain(all -> {
                    List<Violation> violations = new ArrayList<>();
                    SprintRules.name(command.name(), violations);
                    SprintRules.goal(command.goal(), violations);
                    SprintRules.dates(command.start(), command.end(), violations);
                    Optional<KeyedBoard> board = board(ws.key(), all, command.board(), violations);
                    if (!violations.isEmpty()) {
                        throw rejected(violations);
                    }
                    NewSprint draft = new NewSprint(ws.id(), board.orElseThrow().board().id(), command.name(),
                            command.goal(), command.start(), command.end());
                    return sprints.create(draft, command.origin()).chain(saved -> summary(ws, saved.key()));
                }))
                .onFailure().transform(refusal(command.workspace(), null, null, null));
    }

    /** Starts a planned sprint, if its board has no active one, and answers it as written. */
    public Uni<SprintSummary> start(StartSprint command) {
        return target(command.workspace(), command.sprint())
                .chain(target -> {
                    Sprint sprint = target.sprint();
                    if (sprint.status() != SprintStatus.FUTURE) {
                        throw new IllegalSprintTransitionException("sprint " + sprint.key() + " is " + state(sprint)
                                + "; only a planned sprint starts");
                    }
                    return sprints.findActive(sprint.boardId())
                            .invoke(active -> active.ifPresent(other -> {
                                throw activeConflict(sprint.key(), other.key());
                            }))
                            .chain(() -> sprints.start(sprint.start(), command.origin()))
                            .chain(started -> summary(target.workspace(), started.key()));
                })
                .onFailure().transform(refusal(command.workspace(), command.sprint(), null, null));
    }

    /**
     * Completes the active sprint and moves its unfinished items to {@code moveTo}, or to the
     * backlog: every item of the sprint that is not in an end state of the workspace's workflow. An
     * item that ended without being delivered is finished, so it stays.
     */
    public Uni<SprintSummary> complete(CompleteSprint command) {
        return target(command.workspace(), command.sprint())
                .chain(target -> {
                    Sprint sprint = target.sprint();
                    if (sprint.status() != SprintStatus.ACTIVE) {
                        throw new IllegalSprintTransitionException("sprint " + sprint.key() + " is " + state(sprint)
                                + "; only the active sprint completes");
                    }
                    return destination(target, command.moveTo())
                            .chain(destination -> finishedColumns(target).chain(finished -> sprints.completeLeaving(
                                    sprint.complete(), finished, destination.orElse(null), command.origin())))
                            .chain(completed -> summary(target.workspace(), completed.key()));
                })
                .onFailure().transform(refusal(command.workspace(), command.sprint(), null, null));
    }

    /** Puts the item in the sprint, or takes it out to the backlog, and answers the item as written. */
    public Uni<PlacedItem> scope(ScopeItem command) {
        return writable(command.workspace())
                .chain(ws -> {
                    if (command.expectedVersion() == null) {
                        throw new VersionRequiredException(command.item());
                    }
                    return sprint(ws, command.sprint()).chain(sprint -> items.findPlaced(ws.id(), command.item())
                            .chain(found -> {
                                PlacedItem placed = found.orElseThrow(
                                        () -> UnknownKeyException.item(ws.key(), command.item()));
                                long version = placed.item().version();
                                if (version != command.expectedVersion()) {
                                    throw StaleVersionException.changed(command.item(), command.expectedVersion(),
                                            version);
                                }
                                return checkScope(ws, sprint, placed, command.in())
                                        .chain(() -> items.moveToSprint(placed.item(),
                                                command.in() ? sprint.id() : null, version, command.origin()))
                                        .map(saved -> new PlacedItem(saved, placed.boardKey(), placed.columnKey(),
                                                saved.sprintId() == null ? null : sprint.key()));
                            }));
                })
                .onFailure().transform(refusal(command.workspace(), command.sprint(), command.item(),
                        command.expectedVersion()));
    }

    /**
     * Whether the item may join or leave the sprint: a completed sprint's scope is closed, a sprint
     * scopes the items of its own board, and an item leaves only the sprint it is in, which must
     * not be completed either.
     */
    private Uni<Void> checkScope(WorkspaceSummary ws, Sprint sprint, PlacedItem placed, boolean in) {
        String item = placed.item().key();
        if (sprint.status() == SprintStatus.COMPLETED) {
            throw new SprintScopeException("sprint " + sprint.key() + " is completed; its scope no longer changes");
        }
        if (!in) {
            if (!sprint.key().equals(placed.sprintKey())) {
                throw new SprintScopeException("item " + item + " is not in sprint " + sprint.key());
            }
            return Uni.createFrom().voidItem();
        }
        if (!placed.item().boardId().equals(sprint.boardId())) {
            throw new SprintScopeException("item " + item + " is on board " + placed.boardKey()
                    + ", and sprint " + sprint.key() + " scopes the items of another board");
        }
        if (placed.sprintKey() == null || placed.sprintKey().equals(sprint.key())) {
            return Uni.createFrom().voidItem();
        }
        return sprints.findByKey(ws.id(), placed.sprintKey()).invoke(current -> current
                .filter(s -> s.status() == SprintStatus.COMPLETED)
                .ifPresent(s -> {
                    throw new SprintScopeException("item " + item + " is in sprint " + s.key()
                            + ", which is completed; it stays there");
                }))
                .replaceWithVoid();
    }

    /** The open sprint of the same board that {@code moveTo} names, or none for the backlog. */
    private Uni<Optional<UUID>> destination(Target target, String moveTo) {
        if (moveTo == null) {
            return Uni.createFrom().item(Optional.empty());
        }
        Sprint sprint = target.sprint();
        return sprints.findByKey(target.workspace().id(), moveTo).map(found -> {
            Sprint to = found.orElseThrow(() -> rejected(List.of(ItemRules.violation("moveTo",
                    "workspace " + target.workspace().key() + " has no sprint " + moveTo))));
            destinationProblem(sprint, to).ifPresent(problem -> {
                throw rejected(List.of(ItemRules.violation("moveTo", problem)));
            });
            return Optional.of(to.id());
        });
    }

    /** Why the unfinished items of {@code sprint} cannot go to {@code to}, if they cannot. */
    private static Optional<String> destinationProblem(Sprint sprint, Sprint to) {
        if (to.id().equals(sprint.id())) {
            return Optional.of("the unfinished items of sprint " + sprint.key() + " leave it; name another sprint, or"
                    + " none for the backlog");
        }
        if (!to.boardId().equals(sprint.boardId())) {
            return Optional.of("sprint " + to.key() + " scopes the items of another board");
        }
        if (to.status() == SprintStatus.COMPLETED) {
            return Optional.of("sprint " + to.key() + " is completed");
        }
        return Optional.empty();
    }

    /**
     * The columns of the sprint's board whose state is an end state of the workspace's workflow,
     * whatever its outcome: an item there is finished.
     */
    private Uni<List<UUID>> finishedColumns(Target target) {
        return workspaces.findConfiguration(target.workspace().key())
                .chain(found -> found.map(config -> chains.effective(config).map(Optional::of))
                        .orElseGet(() -> Uni.createFrom().item(Optional.<Map<String, Object>>empty())))
                .map(effective -> effective.map(FormConfig::of))
                .chain(form -> boards.findByWorkspace(target.workspace().id()).map(all -> all.stream()
                        .map(KeyedBoard::board)
                        .filter(b -> b.id().equals(target.sprint().boardId()))
                        .flatMap(b -> b.columns().stream())
                        .filter(column -> form.map(f -> f.state(column.key()).ended()).orElse(false))
                        .map(BoardColumn::id)
                        .toList()));
    }

    /** The workspace, if it exists and a client may write to it. */
    private Uni<WorkspaceSummary> writable(String workspace) {
        return workspaces.findSummary(workspace).map(found -> {
            WorkspaceSummary ws = found.orElseThrow(() -> UnknownKeyException.workspace(workspace));
            if (ws.readOnly()) {
                throw new ReadOnlyWorkspaceException(workspace, ws.source());
            }
            return ws;
        });
    }

    private Uni<Sprint> sprint(WorkspaceSummary ws, String key) {
        return sprints.findByKey(ws.id(), key)
                .map(found -> found.orElseThrow(() -> UnknownKeyException.sprint(ws.key(), key)));
    }

    private Uni<Target> target(String workspace, String sprint) {
        return writable(workspace).chain(ws -> sprint(ws, sprint).map(found -> new Target(ws, found)));
    }

    private Uni<SprintSummary> summary(WorkspaceSummary ws, String key) {
        return sprints.findSummary(ws.id(), key)
                .map(found -> found.orElseThrow(() -> UnknownKeyException.sprint(ws.key(), key)));
    }

    /** The named board, or the workspace's first; a key that names none is a violation. */
    private static Optional<KeyedBoard> board(String workspace, List<KeyedBoard> all, String key,
                                              List<Violation> violations) {
        Optional<KeyedBoard> board = key == null
                ? all.stream().findFirst()
                : all.stream().filter(b -> b.key().equals(key)).findFirst();
        if (board.isEmpty()) {
            violations.add(ItemRules.violation("board", key == null
                    ? "workspace " + workspace + " has no board"
                    : "workspace " + workspace + " has no board " + key));
        }
        return board;
    }

    private static CommandRejectedException rejected(List<Violation> violations) {
        return new CommandRejectedException("the sprint breaks the workspace's rules", violations);
    }

    private static ActiveSprintConflictException activeConflict(String sprint, String active) {
        return new ActiveSprintConflictException("sprint " + sprint + " cannot start: sprint " + active
                + " is active on its board, and a board has one active sprint; complete " + active + " first");
    }

    /** "planned", "active" or "completed". */
    private static String state(Sprint sprint) {
        return switch (sprint.status()) {
            case FUTURE -> "planned";
            case ACTIVE, COMPLETED -> sprint.status().name().toLowerCase(Locale.ROOT);
        };
    }

    /**
     * What the persistence layer's refusals mean to the command's caller, named by keys: the write
     * checks the binding, the sprint's state and the item's version again under the lock.
     */
    private static Function<Throwable, Throwable> refusal(String workspace, String sprint, String item,
                                                          Long expected) {
        return failure -> switch (failure) {
            case CommandException known -> known;
            case SourceBoundWorkspaceException bound -> new ReadOnlyWorkspaceException(workspace, bound.source());
            case ActiveSprintConflictException race when race.getCause() != null ->
                    new ActiveSprintConflictException("sprint " + sprint + " cannot start: another sprint became active"
                            + " on its board first, and a board has one active sprint");
            case ItemVersionConflictException stale -> StaleVersionException.changed(item, stale.expected(),
                    stale.actual());
            case ItemNotFoundException _ when expected != null -> StaleVersionException.deleted(item, expected);
            case PlacementException _ when item != null -> new SprintScopeException("the scope of sprint " + sprint
                    + " or the sprint of item " + item + " changed meanwhile; read them again");
            case PlacementException _ -> new CommandRejectedException("the sprint breaks the workspace's rules",
                    List.of(ItemRules.violation("moveTo", "the sprint the unfinished items go to is no longer open")));
            default -> failure;
        };
    }

    private record Target(WorkspaceSummary workspace, Sprint sprint) {
    }
}
