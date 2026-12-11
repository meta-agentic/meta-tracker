import { lazy, Suspense, useEffect, useMemo } from "react";
import { useTranslation } from "react-i18next";
import { useWorkspaceStore } from "../store/workspaceStore";
import { boardColumns, selectActiveBoard } from "../store/selectors";
import { dict } from "../store/dict";
import { rememberBoardColumnCount } from "../store/boardShape";
import { filterIssues, isFilterActive, useBoardFilter } from "../store/boardFilter";
import type { Board, Epic, ID, Issue } from "../store/types";
import { useItemWrites } from "../forms/itemWritesContext";
import { BoardColumn } from "./BoardColumn";
import { IssueCard } from "./IssueCard";
import { BoardIcon, SearchIcon } from "./icons";
import { EmptyState } from "./states";

// The drag library loads with the first board a client may write to: a read-only board never needs it.
const EditableBoard = lazy(() => import("./EditableBoard").then((module) => ({ default: module.EditableBoard })));

export interface BoardViewProps {
  onOpenIssue: (issueId: ID) => void;
  /** Shows only these items, in the board's columns: the Sprint tab's view of one sprint. */
  only?: ReadonlySet<ID>;
}

/**
 * Renders the active board from the flat store. Because every board's data is
 * already normalized in memory and cache-hydrated, switching boards only swaps
 * `activeBoardId` — this component recomputes from O(1) maps with no fetch and
 * no loading state.
 *
 * The grouping is derived in a `useMemo` over stable store slices rather than in
 * the zustand selector itself: a selector that allocated a fresh object on every
 * call would defeat `useSyncExternalStore`'s snapshot caching and loop.
 */
export function BoardView({ onOpenIssue, only }: BoardViewProps) {
  const { t } = useTranslation();
  const writes = useItemWrites();
  const board = useWorkspaceStore(selectActiveBoard);
  const issuesById = useWorkspaceStore((s) => s.issuesById);
  const epicsById = useWorkspaceStore((s) => s.epicsById);
  const boardIssueIds = useWorkspaceStore((s) => s.boardIssueIds);

  const [filter] = useBoardFilter();
  const filtering = isFilterActive(filter);

  // `only` narrows to the sprint; the filter narrows what is left. Both are
  // applied here, in the columns, so a card the filter hides is not "off the
  // board": the Sprint tab's notes count by column and board alone.
  const { columns, before, after } = useMemo(() => {
    const kept = dict<Issue[]>();
    let total = 0;
    let shown = 0;
    if (board) {
      const all = boardColumns(issuesById, boardIssueIds, board.id);
      // Only the columns the board shows: an item in a column kept off the
      // board has no card here, so it counts toward nothing.
      for (const { id: columnId } of board.columns) {
        const issues = all[columnId] ?? [];
        const scoped = only ? issues.filter((issue) => only.has(issue.id)) : issues;
        const matching = filterIssues(scoped, epicsById, filter);
        kept[columnId] = matching;
        total += scoped.length;
        shown += matching.length;
      }
    }
    return { columns: kept, before: total, after: shown };
  }, [board, issuesById, epicsById, boardIssueIds, only, filter]);

  const columnCount = board?.columns.length ?? 0;
  useEffect(() => rememberBoardColumnCount(columnCount), [columnCount]);

  if (!board) return <p className="vec-muted-note">{t("board.empty")}</p>;

  if (board.columns.length === 0) {
    return (
      <EmptyState
        icon={<BoardIcon size={22} />}
        title={t("board.noColumns.title")}
        body={t("board.noColumns.body")}
      />
    );
  }

  // Items exist but the filter hides them all: not the same as an empty board.
  if (filtering && before > 0 && after === 0) {
    return (
      <EmptyState
        icon={<SearchIcon size={22} />}
        title={t("filter.noMatch.title")}
        body={t("filter.noMatch.body")}
      />
    );
  }

  // A workspace a client may write to takes drags, renames and deletes; one
  // bound to its source, or whose writability is not known yet, shows the cards
  // alone. So does the Sprint tab (`only`), which shows a sprint read-only.
  const cards = <CardsBoard board={board} columns={columns} epicsById={epicsById} onOpenIssue={onOpenIssue} />;
  if (only === undefined && writes !== null && writes.readOnly === false && writes.configuration !== null) {
    // Until the editable board has loaded, the cards show as they are, without their handles.
    return (
      <Suspense fallback={cards}>
        <EditableBoard
          board={board}
          columns={columns}
          epicsById={epicsById}
          writes={writes}
          cfg={writes.configuration}
          onOpenIssue={onOpenIssue}
        />
      </Suspense>
    );
  }
  return cards;
}

interface CardsBoardProps {
  board: Board;
  columns: Record<ID, Issue[]>;
  epicsById: Record<ID, Epic>;
  onOpenIssue: (issueId: ID) => void;
}

/** The board's cards, to read and open: no drag, rename or delete. */
function CardsBoard({ board, columns, epicsById, onOpenIssue }: CardsBoardProps) {
  return (
    <div className="vec-board">
      {board.columns.map((column) => (
        <BoardColumn key={column.id} column={column} issues={columns[column.id] ?? []}>
          {(shown) =>
            shown.map((issue) => (
              <IssueCard
                key={issue.id}
                issue={issue}
                epic={issue.epicId ? (epicsById[issue.epicId] ?? null) : null}
                onOpen={onOpenIssue}
              />
            ))
          }
        </BoardColumn>
      ))}
    </div>
  );
}
