import type { ID, Issue } from "../store/types";

/** Where a dragged card is over: a card, and whether it is past that card's middle, or a column itself. */
export type DropOver = { kind: "card"; id: ID; below: boolean } | { kind: "column"; id: ID };

/** Where a drop puts a card: its column, and the cards it lands between, as the column shows them. */
export interface DropTarget {
  column: ID;
  before: Issue | null;
  after: Issue | null;
  /** Its place in the column, counted from 0, once it is there. */
  index: number;
}

/**
 * Where a drop puts the card `activeId`, given each column's cards in the
 * order shown (after the filter, before the "+N more" cut, which is `limit`).
 * Null when the card would stay where it is, or the target is not a column of
 * this board.
 *
 * Over a card of its own column, the card takes that card's place, as a
 * sortable list does: after it when it came from above, before it when it came
 * from below. Over a card of another column, it goes before that card or,
 * past its middle, after it. Over a column and no card, it goes after the
 * last card the column shows, so a column that shows 50 of its cards takes the
 * drop as its 51st, the first of the "+N more".
 */
export function dropTarget(
  columns: Readonly<Record<ID, readonly Issue[]>>,
  limit: number,
  activeId: ID,
  over: DropOver,
): DropTarget | null {
  const from = columnOf(columns, activeId);
  if (from === null) return null;
  const to = over.kind === "column" ? over.id : columnOf(columns, over.id);
  if (to === null || !Object.hasOwn(columns, to)) return null;
  if (over.kind === "card" && over.id === activeId) return null;

  const original = columns[to];
  const others = original.filter((issue) => issue.id !== activeId);
  let index: number;
  if (over.kind === "column") {
    index = Math.min(others.length, limit);
  } else {
    const at = others.findIndex((issue) => issue.id === over.id);
    const after =
      to === from
        ? original.findIndex((issue) => issue.id === activeId) < original.findIndex((issue) => issue.id === over.id)
        : over.below;
    index = after ? at + 1 : at;
  }

  if (to === from && original[index]?.id === activeId) return null;
  return { column: to, before: others[index - 1] ?? null, after: others[index] ?? null, index };
}

function columnOf(columns: Readonly<Record<ID, readonly Issue[]>>, id: ID): ID | null {
  for (const [column, issues] of Object.entries(columns)) {
    if (issues.some((issue) => issue.id === id)) return column;
  }
  return null;
}

/**
 * A dense-enough `order` between two cards, for the store until the server's
 * answer replaces it: the store sorts on it as a number, so a fraction works.
 */
export function orderBetween(before: Issue | null, after: Issue | null): number {
  if (before && after) return (before.order + after.order) / 2;
  if (before) return before.order + 1;
  if (after) return after.order - 1;
  return 0;
}

/**
 * The `order` that puts a card with `rank` where a snapshot will: among the
 * column's other cards, sorted by `order`, after every card whose rank sorts
 * before it, ties broken by key as the adapter breaks them. Null when a card
 * carries no rank, so there is nothing to sort by.
 */
export function orderForRank(others: readonly Issue[], rank: string, key: string): number | null {
  if (others.some((issue) => issue.rank === undefined)) return null;
  const at = others.findIndex((issue) => issue.rank! > rank || (issue.rank === rank && issue.key > key));
  const index = at < 0 ? others.length : at;
  return orderBetween(others[index - 1] ?? null, others[index] ?? null);
}
