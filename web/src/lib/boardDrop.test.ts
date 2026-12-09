import type { Issue } from "../store/types";
import { dropTarget, moveInto, orderBetween, orderForRank, positionOf, samePlace, type DropOver } from "./boardDrop";

function card(id: string, order: number, rank?: string): Issue {
  return {
    ...(rank === undefined ? {} : { rank }),
    id, key: id, boardId: "B", epicId: null, columnId: "", title: id, order,
    startDate: null, dueDate: null, storyPoints: null, type: "story", labels: [], priority: null,
    description: null, dependsOn: [], relates: [],
  };
}

/** Three columns: todo A B C, doing D E, done empty; at most 2 shown per column in the "limited" cases. */
const columns = {
  todo: [card("A", 0), card("B", 1), card("C", 2)],
  doing: [card("D", 0), card("E", 1)],
  done: [],
};

type Expected = [column: string, before: string | null, after: string | null, index: number] | null;

/** One drag each: the card, where it is over, the column limit, and where it lands. */
const CASES: [string, string, DropOver, number, Expected][] = [
  ["down its own column, over the next card", "A", { kind: "card", id: "B", below: false }, 50, ["todo", "B", "C", 1]],
  ["down its own column, over the last card", "A", { kind: "card", id: "C", below: false }, 50, ["todo", "C", null, 2]],
  ["up its own column, over the first card", "C", { kind: "card", id: "A", below: true }, 50, ["todo", null, "A", 0]],
  ["over itself", "B", { kind: "card", id: "B", below: false }, 50, null],
  ["over its own column, already last", "C", { kind: "column", id: "todo" }, 50, null],
  ["over its own column, not last", "A", { kind: "column", id: "todo" }, 50, ["todo", "C", null, 2]],
  ["into another column, above a card's middle", "A", { kind: "card", id: "E", below: false }, 50, ["doing", "D", "E", 1]],
  ["into another column, below a card's middle", "A", { kind: "card", id: "E", below: true }, 50, ["doing", "E", null, 2]],
  ["into another column, above its first card", "B", { kind: "card", id: "D", below: false }, 50, ["doing", null, "D", 0]],
  ["into an empty column", "D", { kind: "column", id: "done" }, 50, ["done", null, null, 0]],
  ["into a column showing fewer cards than it has", "D", { kind: "column", id: "todo" }, 2, ["todo", "B", "C", 2]],
  ["into a column that is not on the board", "A", { kind: "column", id: "archive" }, 50, null],
  ["a card that is not on the board", "Z", { kind: "column", id: "doing" }, 50, null],
];

describe("dropTarget", () => {
  it("has a case for each way a card can be over something", () => {
    expect(CASES.length).toBeGreaterThan(10);
  });

  it.each(CASES)("%s", (_, active, over, limit, expected) => {
    const target = dropTarget(columns, limit, active, over);
    expect(target && [target.column, target.before?.id ?? null, target.after?.id ?? null, target.index]).toEqual(expected);
  });
});

describe("orderBetween", () => {
  it.each([
    ["between two cards", card("A", 1), card("B", 2), 1.5],
    ["after the last card", card("A", 4), null, 5],
    ["before the first card", null, card("A", 0), -1],
    ["in an empty column", null, null, 0],
  ] as const)("%s", (_, before, after, expected) => {
    expect(orderBetween(before, after)).toBe(expected);
  });
});

describe("orderForRank", () => {
  const column = [card("K-1", 0, "1"), card("K-2", 1, "10"), card("K-4", 2, "b")];

  it.each([
    ["before every rank", "0", "K-9", -1],
    ["between two ranks", "a", "K-9", 1.5],
    ["after every rank", "c", "K-9", 3],
    ["on a tied rank, with a key that sorts after", "10", "K-3", 1.5],
    ["on a tied rank, with a key that sorts before", "10", "K-0", 0.5],
  ] as const)("%s", (_, rank, key, expected) => {
    expect(orderForRank(column, rank, key)).toBe(expected);
  });

  it("is 0 in an empty column", () => {
    expect(orderForRank([], "a", "K-9")).toBe(0);
  });

  it("is null when a card carries no rank", () => {
    expect(orderForRank([card("K-1", 0, "1"), card("K-2", 1)], "a", "K-9")).toBeNull();
  });
});

describe("positionOf", () => {
  it.each([
    ["the first card of a column", "A", ["todo", null, "B", 0]],
    ["a card between two", "B", ["todo", "A", "C", 1]],
    ["the last card of a column", "E", ["doing", "D", null, 1]],
    ["a card no column holds", "Z", null],
  ] as const)("%s", (_, id, expected) => {
    const at = positionOf(columns, id);
    expect(at && [at.column, at.before?.id ?? null, at.after?.id ?? null, at.index]).toEqual(expected);
  });
});

describe("samePlace", () => {
  it.each([
    ["the same column and neighbours", { column: "todo", before: "A", after: "C" }, true],
    ["another column", { column: "doing", before: "A", after: "C" }, false],
    ["another card before it", { column: "todo", before: null, after: "C" }, false],
    ["another card after it", { column: "todo", before: "A", after: null }, false],
  ] as const)("%s", (_, other, expected) => {
    const b = positionOf(columns, "B")!;
    const target = { column: other.column, before: other.before ? card(other.before, 0) : null, after: other.after ? card(other.after, 0) : null, index: 9 };
    expect(samePlace(b, target)).toBe(expected);
  });
});

describe("moveInto", () => {
  const ids = (next: Record<string, Issue[]>) => Object.fromEntries(Object.entries(next).map(([k, v]) => [k, v.map((i) => i.id)]));

  it.each([
    ["into another column, at its top", "A", "doing", 0, { todo: ["B", "C"], doing: ["A", "D", "E"], done: [] }],
    ["into another column, between two cards", "A", "doing", 1, { todo: ["B", "C"], doing: ["D", "A", "E"], done: [] }],
    ["into another column, past its end", "A", "doing", 9, { todo: ["B", "C"], doing: ["D", "E", "A"], done: [] }],
    ["into an empty column", "D", "done", 0, { todo: ["A", "B", "C"], doing: ["E"], done: ["D"] }],
    ["within its own column", "A", "todo", 2, { todo: ["B", "C", "A"], doing: ["D", "E"], done: [] }],
    ["into a column that is not on the board", "A", "archive", 0, { todo: ["A", "B", "C"], doing: ["D", "E"], done: [] }],
    ["a card no column holds", "Z", "doing", 0, { todo: ["A", "B", "C"], doing: ["D", "E"], done: [] }],
  ] as const)("%s", (_, id, to, index, expected) => {
    expect(ids(moveInto(columns, id, to, index))).toEqual(expected);
  });

  it("leaves the columns it does not change as they were", () => {
    const next = moveInto(columns, "A", "doing", 0);
    expect(next.done).toBe(columns.done);
    expect(columns.todo.map((i) => i.id)).toEqual(["A", "B", "C"]);
  });
});
