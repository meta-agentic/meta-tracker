import { useCallback, useEffect, useMemo, useRef, useState, type ReactNode } from "react";
import { createPortal } from "react-dom";
import { useTranslation } from "react-i18next";
import {
  closestCenter,
  closestCorners,
  DndContext,
  DragOverlay,
  KeyboardSensor,
  MeasuringStrategy,
  PointerSensor,
  pointerWithin,
  useDroppable,
  useSensor,
  useSensors,
  type Active,
  type Announcements,
  type CollisionDetection,
  type DragEndEvent,
  type DragOverEvent,
  type DragStartEvent,
  type Over,
} from "@dnd-kit/core";
import { SortableContext, sortableKeyboardCoordinates, verticalListSortingStrategy } from "@dnd-kit/sortable";
import { MovePrompt } from "../forms/ItemForms";
import type { ItemWrites } from "../forms/itemWritesContext";
import type { Effective, FieldViolation } from "../forms/rules";
import { useBoardWrites, type BoardWrites, type PendingMove } from "../forms/useBoardWrites";
import { promptWrite } from "../forms/writes";
import { dropTarget, moveInto, positionOf, samePlace, type DropTarget } from "../lib/boardDrop";
import type { Board, Column, Epic, ID, Issue } from "../store/types";
import { BoardColumn, COLUMN_CARD_LIMIT } from "./BoardColumn";
import { ConfirmDialog } from "./ConfirmDialog";
import { EditableCard } from "./EditableCard";
import { CloseIcon } from "./icons";
import { IssueCard } from "./IssueCard";
import { useModal } from "./useModal";

const COLUMN_PREFIX = "column:";
const MEASURING = { droppable: { strategy: MeasuringStrategy.Always } };

/** A column as a drop target, so an empty column, and the space under its cards, take a card. */
function DroppableColumn(props: { column: Column; issues: Issue[]; keep: ID | null; children: (shown: Issue[]) => ReactNode }) {
  const { setNodeRef, isOver } = useDroppable({
    id: `${COLUMN_PREFIX}${props.column.id}`,
    data: { kind: "column", column: props.column.id },
  });
  return (
    <BoardColumn column={props.column} issues={props.issues} columnRef={setNodeRef} dropping={isOver} keep={props.keep}>
      {props.children}
    </BoardColumn>
  );
}

/**
 * A pointer drops on the card under it, or, between cards and below them, on
 * the column's card nearest to it; on an empty column, on the column. The
 * keyboard moves a card from target to target, so it takes the target its
 * moved card sits on.
 */
const collision: CollisionDetection = (args) => {
  if (!args.pointerCoordinates) return closestCorners(args);
  const under = pointerWithin(args);
  const card = under.find((hit) => !String(hit.id).startsWith(COLUMN_PREFIX));
  if (card) return [card];
  const column = under.find((hit) => String(hit.id).startsWith(COLUMN_PREFIX));
  if (!column) return [];
  const columnId = String(column.id).slice(COLUMN_PREFIX.length);
  const cards = args.droppableContainers.filter(
    (container) => container.data.current?.kind === "card" && container.data.current?.sortable?.containerId === columnId,
  );
  const nearest = cards.length > 0 ? closestCenter({ ...args, droppableContainers: cards }) : [];
  return nearest.length > 0 ? nearest : [column];
};

/** The move prompt after a drop, as a modal sheet over the board. */
function MovePromptSheet({ pending, cfg, stateName, edits }: { pending: PendingMove; cfg: Effective; stateName: string; edits: BoardWrites }) {
  const { t } = useTranslation();
  const rootRef = useRef<HTMLDivElement>(null);
  const panelRef = useRef<HTMLElement>(null);
  const [values, setValues] = useState<Record<string, string>>({});
  const [violations, setViolations] = useState<FieldViolation[]>([]);
  const [formError, setFormError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  useModal(rootRef, panelRef, edits.cancelPending);

  useEffect(() => {
    panelRef.current?.querySelector<HTMLElement>("input, select, textarea, [role='combobox']")?.focus();
  }, []);

  async function submit() {
    const write = promptWrite(cfg, pending.item, pending.to, pending.definition, values);
    setFormError(null);
    if (write.violations.length > 0) return setViolations(write.violations);
    setBusy(true);
    const refused = await edits.movePrompted(pending, write.fields);
    setBusy(false);
    if (refused) {
      setViolations(refused.violations);
      setFormError(refused.message);
    }
  }

  return createPortal(
    <div className="vec-sheet-root" ref={rootRef}>
      <div className="vec-scrim" aria-hidden="true" onClick={edits.cancelPending} />
      <aside ref={panelRef} className="vec-sheet" role="dialog" aria-modal="true" aria-labelledby="vec-move-prompt-title" tabIndex={-1}>
        <div className="vec-sheet__head">
          <h2 id="vec-move-prompt-title" className="vec-form__title">
            {t("board.moveTitle", { key: pending.issue.key, state: stateName })}
          </h2>
          <button type="button" className="vec-icon-button vec-sheet__close" aria-label={t("detail.close")} onClick={edits.cancelPending}>
            <CloseIcon />
          </button>
        </div>
        <div className="vec-sheet__body">
          <MovePrompt
            definition={pending.definition}
            values={values}
            violations={violations}
            formError={formError}
            busy={busy}
            stateName={stateName}
            onChange={(path, value) => setValues({ ...values, [path]: value })}
            onSubmit={() => void submit()}
            onCancel={edits.cancelPending}
          />
        </div>
      </aside>
    </div>,
    document.body,
  );
}

/** The card the keyboard or a dialog should land on: the one whose open button names `issueId`. */
function focusCard(issueId: ID | null) {
  if (issueId === null) return;
  for (const card of document.querySelectorAll<HTMLElement>(".vec-board [data-issue-id]")) {
    if (card.dataset.issueId === issueId) return card.focus();
  }
}

export interface EditableBoardProps {
  board: Board;
  /** Each column's cards, as the board shows them: filtered, in rank order, not yet cut at the limit. */
  columns: Record<ID, Issue[]>;
  epicsById: Record<ID, Epic>;
  writes: ItemWrites;
  /** The workspace's effective configuration: what a drop checks a state's needs against. */
  cfg: Effective;
  onOpenIssue: (issueId: ID) => void;
}

/**
 * The board of a workspace a client may write to, through the item write API: a card
 * is dragged to another place or column, renamed on the card, and deleted
 * after the app's own confirmation. A drag works from the keyboard on the
 * card's handle and is announced to screen readers in the reader's language.
 */
export function EditableBoard({ board, columns, epicsById, writes, cfg, onOpenIssue }: EditableBoardProps) {
  const { t } = useTranslation();
  const columnName = useCallback((id: ID) => board.columns.find((c) => c.id === id)?.name ?? id, [board]);
  const edits = useBoardWrites(writes, cfg, columnName);
  const [activeId, setActiveId] = useState<ID | null>(null);
  const [deleting, setDeleting] = useState<Issue | null>(null);
  const [deleteError, setDeleteError] = useState<string | null>(null);
  const [deleteBusy, setDeleteBusy] = useState(false);
  const sensors = useSensors(
    useSensor(PointerSensor, { activationConstraint: { distance: 5 } }),
    useSensor(KeyboardSensor, { coordinateGetter: sortableKeyboardCoordinates }),
  );

  const located = useCallback(
    (id: ID) => {
      for (const [column, issues] of Object.entries(columns)) {
        const index = issues.findIndex((issue) => issue.id === id);
        if (index >= 0) return { column, index, issue: issues[index] };
      }
      return null;
    },
    [columns],
  );

  // While a card is dragged over another column it is shown there, in this
  // copy of the columns, so its place and the gap it opens follow the pointer
  // as a real card would. The ref is what the drag's handlers read; the state
  // is what renders. The store changes only when the card is dropped.
  const [preview, setPreview] = useState<Record<ID, Issue[]> | null>(null);
  const previewRef = useRef<Record<ID, Issue[]> | null>(null);
  const justMoved = useRef(false);
  // Right after the card has been put into another column the board has not been measured again:
  // until the next frame it is over its own new place, or the stale layout would send it back.
  const detect = useCallback<CollisionDetection>((args) => (justMoved.current ? [{ id: args.active.id }] : collision(args)), []);
  // The place the last drag event put the card, for its announcement: null when that is where it started.
  const lastTarget = useRef<DropTarget | null>(null);

  useEffect(() => {
    if (!justMoved.current) return;
    const frame = requestAnimationFrame(() => (justMoved.current = false));
    return () => cancelAnimationFrame(frame);
  }, [preview]);

  function showPreview(next: Record<ID, Issue[]> | null) {
    previewRef.current = next;
    setPreview(next);
  }

  /** One step of a drag, against the columns as they show now: where `over` puts the card. */
  const step = useCallback(
    (shown: Record<ID, Issue[]>, active: Active, over: Over): DropTarget | null => {
      const id = String(active.id);
      if (String(over.id) === id) return null;
      if (over.data.current?.kind === "column") {
        return dropTarget(shown, COLUMN_CARD_LIMIT, id, { kind: "column", id: over.data.current.column as ID });
      }
      const moved = active.rect.current.translated;
      const below = moved ? moved.top + moved.height / 2 > over.rect.top + over.rect.height / 2 : false;
      return dropTarget(shown, COLUMN_CARD_LIMIT, id, { kind: "card", id: String(over.id), below });
    },
    [],
  );

  /**
   * Where the card lands if dropped now: where `over` puts it, or, when that
   * changes nothing, where it is shown. Null when that is where it started,
   * or it is over nothing.
   */
  const landing = useCallback(
    (active: Active, over: Over | null): DropTarget | null => {
      if (!over) return null;
      const id = String(active.id);
      const shown = previewRef.current ?? columns;
      const target = step(shown, active, over) ?? positionOf(shown, id);
      const home = positionOf(columns, id);
      return target && home && !samePlace(target, home) ? target : null;
    },
    [columns, step],
  );

  // Whether the card has been over somewhere else since it was picked up: only
  // then is being over its own place again news. Read by the announcements, not in render.
  const wandered = useRef(false);
  const announcements = useMemo<Announcements>(() => {
    const keyOf = (active: Active) => located(String(active.id))?.issue.key ?? String(active.id);
    const home = (active: Active) => located(String(active.id));
    // The drag's own handlers run first and leave where the card lands in `lastTarget`.
    return {
      onDragStart: ({ active }) => {
        wandered.current = false;
        const at = home(active);
        return t("board.drag.start", { key: keyOf(active), column: columnName(at?.column ?? ""), position: (at?.index ?? 0) + 1 });
      },
      onDragOver: ({ active, over }) => {
        if (!over) return t("board.drag.outside", { key: keyOf(active) });
        const target = lastTarget.current;
        if (!target) {
          if (!wandered.current) return undefined;
          return t("board.drag.overHome", { key: keyOf(active), column: columnName(home(active)?.column ?? "") });
        }
        wandered.current = true;
        return t("board.drag.over", { key: keyOf(active), column: columnName(target.column), position: target.index + 1 });
      },
      onDragEnd: ({ active }) => {
        const target = lastTarget.current;
        if (!target) return t("board.drag.dropNone", { key: keyOf(active) });
        return t("board.drag.drop", { key: keyOf(active), column: columnName(target.column), position: target.index + 1 });
      },
      onDragCancel: ({ active }) => t("board.drag.cancel", { key: keyOf(active), column: columnName(home(active)?.column ?? "") }),
    };
  }, [columnName, located, t]);

  function onDragStart({ active }: DragStartEvent) {
    lastTarget.current = null;
    justMoved.current = false;
    showPreview(null);
    setActiveId(String(active.id));
  }

  function onDragOver({ active, over }: DragOverEvent) {
    lastTarget.current = landing(active, over);
    if (!over) return;
    const id = String(active.id);
    const shown = previewRef.current ?? columns;
    const next = step(shown, active, over);
    // Within its column the sortable list makes room for it; into another, the card is shown there.
    if (next && next.column !== positionOf(shown, id)?.column) {
      justMoved.current = true;
      showPreview(moveInto(shown, id, next.column, next.index));
    }
  }

  function onDragEnd({ active, over }: DragEndEvent) {
    const target = landing(active, over);
    lastTarget.current = target;
    const issue = located(String(active.id))?.issue;
    // The store takes the card in this same render, so the drop lands where the card stays.
    if (target && issue) void edits.move(issue, target.column, target.before, target.after);
    justMoved.current = false;
    showPreview(null);
    setActiveId(null);
  }

  function onDragCancel() {
    lastTarget.current = null;
    justMoved.current = false;
    showPreview(null);
    setActiveId(null);
  }

  async function confirmDelete() {
    if (!deleting) return;
    const at = located(deleting.id);
    const neighbours = at ? columns[at.column] : [];
    const next = at ? (neighbours[at.index + 1] ?? neighbours[at.index - 1] ?? null) : null;
    setDeleteBusy(true);
    // The item as the board holds it now: after a 412 that is the version someone else saved.
    const outcome = await edits.remove(at?.issue ?? deleting);
    setDeleteBusy(false);
    if (!outcome.ok) return setDeleteError(outcome.message);
    setDeleting(null);
    setDeleteError(null);
    // The deleted card is gone: the keyboard lands on its neighbour rather than on the page.
    requestAnimationFrame(() => focusCard(next?.id ?? null));
  }

  const active = activeId ? located(activeId)?.issue : undefined;
  // The dragged card, while it is shown in a column that is not its own: there it is an extra card.
  const visitor = activeId && preview ? activeId : null;
  const home = activeId ? (located(activeId)?.column ?? null) : null;
  const pending = edits.pending;

  // When the move prompt closes, moved or not, the keyboard goes back to the card it was about.
  const prompted = useRef<ID | null>(null);
  useEffect(() => {
    if (pending) {
      prompted.current = pending.issue.id;
    } else if (prompted.current !== null) {
      const id = prompted.current;
      prompted.current = null;
      requestAnimationFrame(() => focusCard(id));
    }
  }, [pending]);
  // A dialog that names an item reads it from the board, so a refresh shows the latest title.
  const deletingNow = deleting ? (located(deleting.id)?.issue ?? deleting) : null;

  return (
    <>
      {edits.error && (
        <p className="vec-form__error vec-board__error" role="alert">
          {edits.error}
        </p>
      )}
      {edits.notice && (
        <p className="vec-muted-note vec-board__notice" role="status">
          {edits.notice}
        </p>
      )}
      <DndContext
        sensors={sensors}
        collisionDetection={detect}
        // A card shown in another column mid-drag moves the cards around it: they are measured as
        // they move, so the pointer is over where they are now, not where they were picked up.
        measuring={MEASURING}
        accessibility={{ announcements, screenReaderInstructions: { draggable: t("board.drag.instructions") } }}
        onDragStart={onDragStart}
        onDragOver={onDragOver}
        onDragEnd={onDragEnd}
        onDragCancel={onDragCancel}
      >
        <div className="vec-board">
          {board.columns.map((column) => (
            <DroppableColumn key={column.id} column={column} issues={(preview ?? columns)[column.id] ?? []} keep={column.id === home ? null : visitor}>
              {(shown) => (
                <SortableContext id={column.id} items={shown.map((issue) => issue.id)} strategy={verticalListSortingStrategy}>
                  {shown.map((issue) => (
                    <EditableCard
                      key={issue.id}
                      issue={issue}
                      epic={issue.epicId ? (epicsById[issue.epicId] ?? null) : null}
                      onOpen={onOpenIssue}
                      rename={edits.rename}
                      onDelete={(target) => {
                        setDeleteError(null);
                        setDeleting(target);
                      }}
                    />
                  ))}
                </SortableContext>
              )}
            </DroppableColumn>
          ))}
        </div>
        <DragOverlay>
          {active ? (
            <div className="vec-card-overlay" inert>
              <IssueCard issue={active} epic={active.epicId ? (epicsById[active.epicId] ?? null) : null} onOpen={() => {}} />
            </div>
          ) : null}
        </DragOverlay>
      </DndContext>
      {pending && (
        <MovePromptSheet
          key={`${pending.issue.id}:${pending.to}`}
          pending={pending}
          cfg={cfg}
          stateName={columnName(pending.to)}
          edits={edits}
        />
      )}
      {deletingNow && (
        <ConfirmDialog
          title={t("board.deleteTitle", { key: deletingNow.key })}
          body={t("board.deleteBody", { title: deletingNow.title })}
          confirmLabel={t("board.deleteConfirm")}
          error={deleteError}
          busy={deleteBusy}
          onConfirm={() => void confirmDelete()}
          onCancel={() => {
            const id = deletingNow.id;
            setDeleting(null);
            setDeleteError(null);
            requestAnimationFrame(() => focusCard(id));
          }}
        />
      )}
    </>
  );
}
