import type { Issue } from "../store/types";
import { dropTarget, orderBetween, type DropOver } from "./boardDrop";

function card(id: string, order: number): Issue {
  return {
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
