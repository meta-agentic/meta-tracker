import { act, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import scrumJson from "../../../vectis-domain/src/test/resources/templates/golden/scrum.v1.resolved.json";
import stageGateJson from "../../../vectis-domain/src/test/resources/templates/golden/stage-gate.v1.resolved.json";
import { ApiError, type WireItem, type WorkspaceApiClient } from "../api";
import { toWorkspaceSnapshot } from "../api/adapter";
import type { WireBoard } from "../api/wire";
import { ItemWritesProvider } from "../forms/ItemWrites";
import type { Effective, FieldViolation } from "../forms/rules";
import { AppProviders } from "../providers/AppProviders";
import { workspaceStore } from "../store/workspaceStore";
import { BoardView } from "./BoardView";

const scrum = scrumJson as unknown as Effective;
const stageGate = stageGateJson as unknown as Effective;

const scrumBoard: WireBoard = {
  key: "W",
  name: "Delivery",
  columns: [
    { key: "backlog", name: "Backlog", ordinal: 0, onBoard: true },
    { key: "todo", name: "To Do", ordinal: 1, onBoard: true },
  ],
};

const gateBoard: WireBoard = {
  key: "W",
  name: "Portfolio",
  columns: [
    { key: "scoping", name: "Scoping", ordinal: 0, onBoard: true },
    { key: "gate-1", name: "Gate 1: go to development", ordinal: 1, onBoard: true },
  ],
};

function item(key: string, column: string, rank: string, over: Partial<WireItem> = {}): WireItem {
  return { key, title: `Item ${key}`, board: "W", column, rank, fields: { type: "story" }, version: 1, sprint: null, ...over };
}

const scrumItems = [item("W-1", "backlog", "a"), item("W-2", "backlog", "b"), item("W-3", "todo", "c"), item("W-4", "todo", "d")];

function problem(status: number, violations: FieldViolation[] = [], detail = "refused"): ApiError {
  return new ApiError("http", `${status}`, { status, problem: { type: "about:blank", title: "t", status, detail, violations } });
}

/** A workspace client that answers the board's reads from `items` and records its writes. */
function fakeClient(cfg: Effective, items: WireItem[], over: Partial<WorkspaceApiClient> = {}, readOnly = false) {
  const byKey = (key: string) => items.find((i) => i.key === key)!;
  const client = {
    workspaceKey: "W",
    getWorkspace: vi.fn(async () => ({ key: "W", name: "W", template: { key: "t", version: 1 }, readOnly })),
    getConfiguration: vi.fn(async () => ({ revision: 1, effective: cfg as unknown as Record<string, never> })),
    getItem: vi.fn(async (key: string) => byKey(key)),
    createItem: vi.fn(async () => items[0]),
    editItem: vi.fn(async (key: string, version: number, body: { title?: string }) => ({ ...byKey(key), ...body, version: version + 1 })),
    moveItem: vi.fn(async (key: string, version: number, body: { column: string; rank?: string }) => ({
      ...byKey(key),
      column: body.column,
      rank: body.rank ?? byKey(key).rank,
      version: version + 1,
    })),
    deleteItem: vi.fn(async () => undefined),
    ...over,
  };
  return client as unknown as WorkspaceApiClient & typeof client;
}

/** A snapshot of the workspace reaching the store, as a refresh brings one. */
function ingest(board: WireBoard, items: WireItem[]) {
  act(() =>
    workspaceStore.getState().ingestSnapshot(
      toWorkspaceSnapshot({ workspace: { key: "W", name: "W", template: { key: "t", version: 1 }, readOnly: false }, boards: [board], items }),
    ),
  );
}

function mount(client: WorkspaceApiClient, board: WireBoard, items: WireItem[], refresh = vi.fn()) {
  ingest(board, items);
  act(() => workspaceStore.getState().setActiveBoard("W"));
  render(
    <AppProviders>
      <ItemWritesProvider client={client} refresh={refresh}>
        <BoardView onOpenIssue={() => {}} />
      </ItemWritesProvider>
    </AppProviders>,
  );
  return refresh;
}

/** The section of the board that is the column named `name`. */
function column(name: string) {
  return screen.getByRole("region", { name });
}

function cardsIn(name: string) {
  return within(column(name))
    .queryAllByRole("button", { name: /^\S+ W-\d+ / })
    .map((card) => card.getAttribute("data-issue-id"));
}

/**
 * jsdom lays nothing out, so the board is given a layout: columns 300px apart,
 * cards 80px apart down them. dnd-kit measures it as it would a real one.
 */
function layOut() {
  vi.spyOn(Element.prototype, "getBoundingClientRect").mockImplementation(function (this: Element) {
    // The card that follows the pointer sits where its inline style puts it, as dnd-kit placed it.
    const overlay = this.querySelector(":scope > .vec-card-overlay") ? this : this.closest(".vec-card-overlay")?.parentElement;
    if (overlay instanceof HTMLElement) {
      const { left, top, width, height } = overlay.style;
      return new DOMRect(parseFloat(left), parseFloat(top), parseFloat(width), parseFloat(height));
    }
    const section = this.closest("section.vec-column");
    if (!section) return new DOMRect(0, 0, 0, 0);
    const columns = [...document.querySelectorAll("section.vec-column")];
    const x = columns.indexOf(section) * 300;
    const shell = this.closest(".vec-card-shell");
    if (!shell) {
      const cards = section.querySelectorAll(".vec-card-shell").length;
      return new DOMRect(x, 0, 280, 100 + cards * 80);
    }
    const index = [...section.querySelectorAll(".vec-card-shell")].indexOf(shell);
    return new DOMRect(x + 10, 60 + index * 80, 260, 70);
  });
  Element.prototype.scrollIntoView ??= () => {};
}

/** jsdom has no PointerEvent: a mouse event that is the primary pointer stands in for it. */
class TestPointerEvent extends MouseEvent {
  readonly isPrimary: boolean;
  readonly pointerId: number;
  constructor(type: string, init: PointerEventInit = {}) {
    super(type, init);
    this.isPrimary = init.isPrimary ?? true;
    this.pointerId = init.pointerId ?? 1;
  }
}

/** Picks the card `key` up with a primary pointer, from its middle, and holds it over (x, y). */
async function pointerHold(key: string, x: number, y: number) {
  const card = screen.getByRole("button", { name: new RegExp(`^\\S+ ${key} `) });
  const start = card.getBoundingClientRect();
  const from = { clientX: start.left + start.width / 2, clientY: start.top + start.height / 2 };
  fireEvent.pointerDown(card, { ...from, isPrimary: true, button: 0 });
  fireEvent.pointerMove(document, { clientX: from.clientX + 10, clientY: from.clientY });
  fireEvent.pointerMove(document, { clientX: x, clientY: y });
  // The board is measured again in the frame after the card changes column.
  await act(async () => {
    await new Promise((resolve) => requestAnimationFrame(resolve));
  });
}

/** Drags the card `key` with a primary pointer, from its middle to (x, y). */
async function pointerDrag(key: string, x: number, y: number) {
  await pointerHold(key, x, y);
  await act(async () => {
    fireEvent.pointerUp(document, { clientX: x, clientY: y });
    // The sensor swallows the click a drop would cause for 50 ms after it.
    await new Promise((resolve) => setTimeout(resolve, 60));
  });
}

/** Lets a keyboard sensor that was just activated start listening. */
async function tick() {
  await act(async () => {
    await new Promise((resolve) => setTimeout(resolve, 0));
  });
}

beforeEach(() => {
  vi.stubGlobal("PointerEvent", TestPointerEvent);
  localStorage.clear();
  workspaceStore.getState().reset();
  act(() => workspaceStore.getState().setLocale("en"));
  layOut();
});

afterEach(() => {
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});

describe("dragging a card", () => {
  it("places it at once between the cards it is dropped between, and moves it there with a rank between theirs", async () => {
    let answer: (value: WireItem) => void = () => {};
    const client = fakeClient(scrum, scrumItems, {
      moveItem: vi.fn(() => new Promise<WireItem>((resolve) => (answer = resolve))),
    });
    mount(client, scrumBoard, scrumItems);
    await screen.findAllByRole("button", { name: /^Move W-1/ });

    // Over the top half of W-4, the second card of To Do (y 140..210).
    await pointerDrag("W-1", 450, 150);

    await waitFor(() => expect(client.moveItem).toHaveBeenCalledWith("W-1", 1, { column: "todo", rank: "ci" }));
    expect(cardsIn("To Do")).toEqual(["W-3", "W-1", "W-4"]);
    await act(async () => answer(item("W-1", "todo", "ci", { version: 2 })));
    expect(workspaceStore.getState().issuesById["W-1"]).toMatchObject({ columnId: "todo", rank: "ci", version: 2 });
  });

  it("takes the card back, and says why, when the server refuses the move", async () => {
    const client = fakeClient(scrum, scrumItems, { moveItem: vi.fn(async () => Promise.reject(problem(422, [], "not now"))) });
    mount(client, scrumBoard, scrumItems);
    await screen.findAllByRole("button", { name: /^Move W-1/ });

    await pointerDrag("W-1", 450, 150);

    expect(await screen.findByRole("alert")).toHaveTextContent("not now");
    expect(cardsIn("Backlog")).toEqual(["W-1", "W-2"]);
    expect(cardsIn("To Do")).toEqual(["W-3", "W-4"]);
  });

  it("says that someone else changed the item, and reloads the board, on a 412", async () => {
    const client = fakeClient(scrum, scrumItems, { moveItem: vi.fn(async () => Promise.reject(problem(412))) });
    const refresh = mount(client, scrumBoard, scrumItems);
    await screen.findAllByRole("button", { name: /^Move W-1/ });

    await pointerDrag("W-1", 450, 150);

    expect(await screen.findByRole("alert")).toHaveTextContent("Someone else changed W-1");
    expect(refresh).toHaveBeenCalled();
    expect(cardsIn("Backlog")).toEqual(["W-1", "W-2"]);
  });

  it("drops a card on the cards a column does not show as the first of them", async () => {
    // To Do holds 55 cards and shows 50: dropped under the 50th, W-1 sorts between the 50th and the 51st.
    const many = Array.from({ length: 55 }, (_, i) => item(`W-${100 + i}`, "todo", `c${String(i).padStart(2, "0")}`));
    const items = [item("W-1", "backlog", "a"), ...many];
    const client = fakeClient(scrum, items);
    mount(client, scrumBoard, items);
    await screen.findAllByRole("button", { name: /^Move W-1/ });
    expect(within(column("To Do")).getByText("+5 more")).toBeInTheDocument();

    await pointerDrag("W-1", 450, 60 + 50 * 80 + 20);

    await waitFor(() => expect(client.moveItem).toHaveBeenCalledWith("W-1", 1, { column: "todo", rank: "c5" }));
  });

  it("moves a card from the keyboard, and announces the pick-up, the target and the drop", async () => {
    const client = fakeClient(scrum, scrumItems);
    mount(client, scrumBoard, scrumItems);
    const handle = await screen.findByRole("button", { name: "Move W-1" });
    expect(handle).toHaveAttribute("aria-roledescription", "draggable card");

    handle.focus();
    fireEvent.keyDown(handle, { code: "Space" });
    await tick();
    expect(await screen.findByText(/Picked up W-1, in Backlog at position 1/)).toBeInTheDocument();

    fireEvent.keyDown(document, { code: "ArrowRight" });
    await tick();
    expect(await screen.findByText(/W-1 is over To Do, at position 1/)).toBeInTheDocument();

    await act(async () => {
      fireEvent.keyDown(document, { code: "Space" });
    });
    expect(await screen.findByText(/W-1 dropped in To Do at position 1/)).toBeInTheDocument();
    await waitFor(() => expect(client.moveItem).toHaveBeenCalledWith("W-1", 1, { column: "todo", rank: "6" }));
  });

  it("puts the card back when Escape cancels a keyboard move", async () => {
    const client = fakeClient(scrum, scrumItems);
    mount(client, scrumBoard, scrumItems);
    const handle = await screen.findByRole("button", { name: "Move W-1" });

    fireEvent.keyDown(handle, { code: "Space" });
    await tick();
    fireEvent.keyDown(document, { code: "ArrowRight" });
    await tick();
    await act(async () => {
      fireEvent.keyDown(document, { code: "Escape" });
    });

    expect(await screen.findByText(/Moving W-1 was cancelled; it is back in Backlog/)).toBeInTheDocument();
    expect(client.moveItem).not.toHaveBeenCalled();
  });
});

describe("while a card is dragged", () => {
  /** The card's faded place on the board, which shows where it would land. */
  function placeholder(name: string, key: string) {
    return within(column(name)).getByRole("button", { name: new RegExp(`^\\S+ ${key} `) }).closest(".vec-card-shell");
  }

  it("shows its place in the column it is over, between the cards it would land between, before anything is sent", async () => {
    const client = fakeClient(scrum, scrumItems);
    mount(client, scrumBoard, scrumItems);
    await screen.findAllByRole("button", { name: /^Move W-1/ });

    // Over the top half of W-4, the second card of To Do.
    await pointerHold("W-1", 450, 150);

    expect(cardsIn("To Do")).toEqual(["W-3", "W-1", "W-4"]);
    expect(cardsIn("Backlog")).toEqual(["W-2"]);
    expect(placeholder("To Do", "W-1")).toHaveAttribute("data-dragging");
    expect(workspaceStore.getState().issuesById["W-1"].columnId).toBe("backlog");
    expect(client.getItem).not.toHaveBeenCalled();

    act(() => {
      fireEvent.pointerUp(document, { clientX: 450, clientY: 150 });
      // The store takes the card in the drop itself, so the render that ends the drag already has it there.
      expect(workspaceStore.getState().issuesById["W-1"].columnId).toBe("todo");
    });
    expect(cardsIn("To Do")).toEqual(["W-3", "W-1", "W-4"]);
    await waitFor(() => expect(client.moveItem).toHaveBeenCalledWith("W-1", 1, { column: "todo", rank: "ci" }));
  });

  it("shows its place among the cards a long column shows, the first of the ones it does not", async () => {
    const many = Array.from({ length: 55 }, (_, i) => item(`W-${100 + i}`, "todo", `c${String(i).padStart(2, "0")}`));
    const items = [item("W-1", "backlog", "a"), ...many];
    const client = fakeClient(scrum, items);
    mount(client, scrumBoard, items);
    await screen.findAllByRole("button", { name: /^Move W-1/ });

    // On its way down the pointer crosses the column's cards before it reaches the end of them.
    await pointerHold("W-1", 450, 60 + 43 * 80 + 20);
    expect(cardsIn("To Do").slice(43, 45)).toEqual(["W-1", "W-143"]);
    expect(cardsIn("To Do")).toHaveLength(51);
    fireEvent.pointerMove(document, { clientX: 450, clientY: 60 + 50 * 80 + 20 });
    await act(async () => {
      await new Promise((resolve) => requestAnimationFrame(resolve));
    });

    // Shown in addition to the 50 cards the column shows, the last of which stays in view.
    expect(cardsIn("To Do")).toHaveLength(51);
    expect(cardsIn("To Do").slice(-1)).toEqual(["W-149"]);
    expect(within(column("To Do")).getByText("+5 more")).toBeInTheDocument();
    await act(async () => {
      fireEvent.pointerUp(document, { clientX: 450, clientY: 60 + 50 * 80 + 20 });
    });
    await waitFor(() => expect(client.moveItem).toHaveBeenCalledWith("W-1", 1, { column: "todo", rank: "c5" }));
  });

  it("goes back to where it started when the drag is cancelled, and the store never moved it", async () => {
    const client = fakeClient(scrum, scrumItems);
    mount(client, scrumBoard, scrumItems);
    const handle = await screen.findByRole("button", { name: "Move W-1" });

    fireEvent.keyDown(handle, { code: "Space" });
    await tick();
    fireEvent.keyDown(document, { code: "ArrowRight" });
    await tick();
    expect(cardsIn("To Do")).toEqual(["W-1", "W-3", "W-4"]);
    await act(async () => {
      fireEvent.keyDown(document, { code: "Escape" });
    });

    expect(cardsIn("Backlog")).toEqual(["W-1", "W-2"]);
    expect(cardsIn("To Do")).toEqual(["W-3", "W-4"]);
    expect(workspaceStore.getState().issuesById["W-1"].columnId).toBe("backlog");
    expect(client.getItem).not.toHaveBeenCalled();
  });
});

describe("a drop no rank fits", () => {
  it("sends nothing for a reorder within its column, since the server would keep the card's rank", async () => {
    const items = [item("W-1", "backlog", "1"), item("W-2", "backlog", "10"), item("W-3", "backlog", "2"), item("W-4", "todo", "d")];
    const client = fakeClient(scrum, items);
    mount(client, scrumBoard, items);
    await screen.findAllByRole("button", { name: /^Move W-3/ });

    // Over the top half of W-2: between "1" and "10" there is no rank.
    await pointerDrag("W-3", 150, 150);

    expect(await screen.findByText(/W-3 dropped in Backlog at position 2/)).toBeInTheDocument();
    expect(client.getItem).not.toHaveBeenCalled();
    expect(client.moveItem).not.toHaveBeenCalled();
    expect(cardsIn("Backlog")).toEqual(["W-1", "W-2", "W-3"]);
  });

  it("moves the card to the other column without a rank, puts it where its own rank sorts, and says so", async () => {
    let answer: (value: WireItem) => void = () => {};
    const items = [item("W-1", "backlog", "a"), item("W-2", "backlog", "b"), item("W-3", "todo", "1"), item("W-4", "todo", "10")];
    const client = fakeClient(scrum, items, { moveItem: vi.fn(() => new Promise<WireItem>((resolve) => (answer = resolve))) });
    mount(client, scrumBoard, items);
    await screen.findAllByRole("button", { name: /^Move W-1/ });

    await pointerDrag("W-1", 450, 150);

    await waitFor(() => expect(client.moveItem).toHaveBeenCalledWith("W-1", 1, { column: "todo" }));
    expect(cardsIn("To Do")).toEqual(["W-3", "W-4", "W-1"]);
    await act(async () => answer(item("W-1", "todo", "a", { version: 2 })));
    expect(await screen.findByText(/W-1 moved to To Do, but not to the place it was dropped/)).toHaveAttribute("role", "status");
    expect(cardsIn("To Do")).toEqual(["W-3", "W-4", "W-1"]);
  });
});

describe("a move while the server answers", () => {
  it("places the card at once, before the item has been read", async () => {
    let read: (value: WireItem) => void = () => {};
    const client = fakeClient(scrum, scrumItems, { getItem: vi.fn(() => new Promise<WireItem>((resolve) => (read = resolve))) });
    mount(client, scrumBoard, scrumItems);
    await screen.findAllByRole("button", { name: /^Move W-1/ });

    await pointerDrag("W-1", 450, 150);

    expect(cardsIn("To Do")).toEqual(["W-3", "W-1", "W-4"]);
    expect(client.moveItem).not.toHaveBeenCalled();
    await act(async () => read(scrumItems[0]));
    await waitFor(() => expect(client.moveItem).toHaveBeenCalledWith("W-1", 1, { column: "todo", rank: "ci" }));
  });

  it("makes a second drag of the card wait for the first, and sends it against the version the first left", async () => {
    const answers: ((value: WireItem) => void)[] = [];
    const client = fakeClient(scrum, scrumItems, { moveItem: vi.fn(() => new Promise<WireItem>((resolve) => answers.push(resolve))) });
    mount(client, scrumBoard, scrumItems);
    await screen.findAllByRole("button", { name: /^Move W-1/ });

    await pointerDrag("W-1", 450, 150);
    await waitFor(() => expect(client.moveItem).toHaveBeenCalledTimes(1));
    // Back over the top half of W-2, now the first card of Backlog.
    await pointerDrag("W-1", 150, 80);
    expect(client.moveItem).toHaveBeenCalledTimes(1);

    await act(async () => answers[0](item("W-1", "todo", "ci", { version: 2 })));

    await waitFor(() => expect(client.moveItem).toHaveBeenLastCalledWith("W-1", 2, { column: "backlog", rank: "6" }));
    await act(async () => answers[1](item("W-1", "backlog", "6", { version: 3 })));
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  it("keeps a snapshot that arrived meanwhile when the move is refused, rather than the card from before the drag", async () => {
    let refuse: (reason: unknown) => void = () => {};
    const client = fakeClient(scrum, scrumItems, { moveItem: vi.fn(() => new Promise<WireItem>((_, reject) => (refuse = reject))) });
    mount(client, scrumBoard, scrumItems);
    await screen.findAllByRole("button", { name: /^Move W-1/ });

    await pointerDrag("W-1", 450, 150);
    await waitFor(() => expect(client.moveItem).toHaveBeenCalled());
    ingest(scrumBoard, [item("W-1", "backlog", "a", { title: "Theirs", version: 3 }), ...scrumItems.slice(1)]);
    await act(async () => refuse(problem(422, [], "not now")));

    expect(await screen.findByRole("alert")).toHaveTextContent("not now");
    expect(workspaceStore.getState().issuesById["W-1"]).toMatchObject({ title: "Theirs", version: 3, columnId: "backlog" });
  });

  it("puts the card where the answer's rank sorts when a snapshot replaced the placement before the answer", async () => {
    let answer: (value: WireItem) => void = () => {};
    const items = [
      item("W-2", "backlog", "0"),
      item("W-5", "backlog", "1"),
      item("W-6", "backlog", "2"),
      item("W-1", "backlog", "a"),
      item("W-3", "todo", "c"),
      item("W-4", "todo", "d"),
      item("W-7", "todo", "e"),
    ];
    const client = fakeClient(scrum, items, { moveItem: vi.fn(() => new Promise<WireItem>((resolve) => (answer = resolve))) });
    mount(client, scrumBoard, items);
    await screen.findAllByRole("button", { name: /^Move W-1/ });

    await pointerDrag("W-1", 450, 150);
    await waitFor(() => expect(client.moveItem).toHaveBeenCalledWith("W-1", 1, { column: "todo", rank: "ci" }));
    // A snapshot taken before the move: W-1 is back in Backlog, fourth.
    ingest(scrumBoard, items);
    await act(async () => answer(item("W-1", "todo", "ci", { version: 2 })));

    expect(cardsIn("To Do")).toEqual(["W-3", "W-1", "W-4", "W-7"]);
  });
});

describe("dropping on a state that needs fields", () => {
  const gateItems = [
    item("W-1", "scoping", "a", { fields: { type: "project" } }),
    item("W-2", "gate-1", "b", { fields: { type: "project", businessCase: "Grow" } }),
  ];

  it("opens the move prompt with exactly the missing fields, and moves with them", async () => {
    const client = fakeClient(stageGate, gateItems);
    mount(client, gateBoard, gateItems);
    await screen.findAllByRole("button", { name: /^Move W-1/ });

    await pointerDrag("W-1", 450, 80);

    const prompt = await screen.findByRole("dialog", { name: "Move W-1 to Gate 1: go to development" });
    expect(within(prompt).getAllByRole("textbox")).toHaveLength(1);
    expect(cardsIn("Scoping")).toEqual(["W-1"]);
    fireEvent.change(within(prompt).getByLabelText(/^Business case/), { target: { value: "A market worth entering" } });
    fireEvent.click(within(prompt).getByRole("button", { name: "Move to Gate 1: go to development" }));

    await waitFor(() =>
      expect(client.moveItem).toHaveBeenCalledWith("W-1", 1, {
        column: "gate-1",
        rank: "6",
        fields: { businessCase: "A market worth entering" },
      }),
    );
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
  });

  it("leaves the card where it was when the prompt is cancelled", async () => {
    const client = fakeClient(stageGate, gateItems);
    mount(client, gateBoard, gateItems);
    await screen.findAllByRole("button", { name: /^Move W-1/ });

    await pointerDrag("W-1", 450, 80);
    const prompt = await screen.findByRole("dialog", { name: /Move W-1 to Gate 1/ });
    fireEvent.click(within(prompt).getByRole("button", { name: "Cancel" }));

    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    expect(client.moveItem).not.toHaveBeenCalled();
    expect(workspaceStore.getState().issuesById["W-1"].columnId).toBe("scoping");
  });
});

describe("renaming a card", () => {
  async function startRename() {
    fireEvent.click(await screen.findByRole("button", { name: "Rename W-1" }));
    return screen.getByRole("textbox", { name: "Title" });
  }

  it("saves the new title against the version the board showed", async () => {
    const client = fakeClient(scrum, scrumItems);
    mount(client, scrumBoard, scrumItems);
    const field = await startRename();
    expect(field).toHaveValue("Item W-1");

    fireEvent.change(field, { target: { value: "Sign in with a passkey" } });
    fireEvent.submit(field);

    await waitFor(() => expect(client.editItem).toHaveBeenCalledWith("W-1", 1, { title: "Sign in with a passkey" }));
    await waitFor(() => expect(screen.queryByRole("textbox", { name: "Title" })).not.toBeInTheDocument());
    expect(screen.getByRole("button", { name: /^Story W-1 Sign in with a passkey/ })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Rename W-1" })).toHaveFocus();
  });

  it("refuses a blank title on the card, without asking the server", async () => {
    const client = fakeClient(scrum, scrumItems);
    mount(client, scrumBoard, scrumItems);
    const field = await startRename();

    fireEvent.change(field, { target: { value: "  " } });
    fireEvent.submit(field);

    expect(await screen.findByRole("alert")).toHaveTextContent("Title is required.");
    expect(field).toHaveAttribute("aria-invalid", "true");
    expect(client.editItem).not.toHaveBeenCalled();
  });

  it("says someone else changed the item on a 412, and shows their title", async () => {
    const theirs = item("W-1", "backlog", "a", { title: "Their title", version: 2 });
    const client = fakeClient(scrum, scrumItems, {
      editItem: vi.fn(async () => Promise.reject(problem(412))),
      getItem: vi.fn(async () => theirs),
    });
    const refresh = mount(client, scrumBoard, scrumItems);
    const field = await startRename();

    fireEvent.change(field, { target: { value: "Mine" } });
    fireEvent.submit(field);

    expect(await screen.findByRole("alert")).toHaveTextContent("Someone else changed this item");
    expect(field).toHaveValue("Their title");
    expect(refresh).toHaveBeenCalled();
    expect(workspaceStore.getState().issuesById["W-1"].version).toBe(2);
  });

  it("shows the rule's message on a 422", async () => {
    const client = fakeClient(scrum, scrumItems, {
      editItem: vi.fn(async () =>
        Promise.reject(problem(422, [{ field: "title", code: "tooLong", message: "a title has at most 500 characters" }])),
      ),
    });
    mount(client, scrumBoard, scrumItems);
    const field = await startRename();

    fireEvent.change(field, { target: { value: "Longer" } });
    fireEvent.submit(field);

    expect(await screen.findByRole("alert")).toHaveTextContent("Title is too long.");
  });

  it("leaves the title as it was on Escape", async () => {
    const client = fakeClient(scrum, scrumItems);
    mount(client, scrumBoard, scrumItems);
    const field = await startRename();

    fireEvent.change(field, { target: { value: "Changed my mind" } });
    fireEvent.keyDown(field, { key: "Escape" });

    expect(screen.queryByRole("textbox", { name: "Title" })).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: /^Story W-1 Item W-1/ })).toBeInTheDocument();
    expect(client.editItem).not.toHaveBeenCalled();
  });
});

describe("deleting a card", () => {
  it("asks in the app's own dialog, with Cancel first, and deletes against the board's version", async () => {
    const confirm = vi.spyOn(window, "confirm");
    const client = fakeClient(scrum, scrumItems);
    mount(client, scrumBoard, scrumItems);

    fireEvent.click(await screen.findByRole("button", { name: "Delete W-1" }));
    const dialog = screen.getByRole("alertdialog", { name: "Delete W-1?" });
    expect(dialog).toHaveAccessibleDescription(/“Item W-1” will be deleted/);
    expect(within(dialog).getByRole("button", { name: "Cancel" })).toHaveFocus();
    fireEvent.click(within(dialog).getByRole("button", { name: "Delete" }));

    await waitFor(() => expect(client.deleteItem).toHaveBeenCalledWith("W-1", 1));
    await waitFor(() => expect(screen.queryByRole("alertdialog")).not.toBeInTheDocument());
    expect(cardsIn("Backlog")).toEqual(["W-2"]);
    expect(confirm).not.toHaveBeenCalled();
  });

  it("deletes nothing when cancelled", async () => {
    const client = fakeClient(scrum, scrumItems);
    mount(client, scrumBoard, scrumItems);

    fireEvent.click(await screen.findByRole("button", { name: "Delete W-1" }));
    fireEvent.click(within(screen.getByRole("alertdialog")).getByRole("button", { name: "Cancel" }));

    expect(screen.queryByRole("alertdialog")).not.toBeInTheDocument();
    expect(client.deleteItem).not.toHaveBeenCalled();
    expect(cardsIn("Backlog")).toEqual(["W-1", "W-2"]);
  });

  it("keeps the dialog open and says why on a 412", async () => {
    const client = fakeClient(scrum, scrumItems, { deleteItem: vi.fn(async () => Promise.reject(problem(412))) });
    mount(client, scrumBoard, scrumItems);

    fireEvent.click(await screen.findByRole("button", { name: "Delete W-1" }));
    fireEvent.click(within(screen.getByRole("alertdialog")).getByRole("button", { name: "Delete" }));

    expect(await within(screen.getByRole("alertdialog")).findByRole("alert")).toHaveTextContent(
      "Someone else changed this item since the board was loaded",
    );
    expect(cardsIn("Backlog")).toEqual(["W-1", "W-2"]);
  });

  it("retries a delete refused with a 412 against the version someone else saved", async () => {
    const deleteItem = vi
      .fn<(key: string, version: number) => Promise<void>>()
      .mockRejectedValueOnce(problem(412))
      .mockResolvedValueOnce(undefined);
    const client = fakeClient(scrum, scrumItems, {
      deleteItem,
      getItem: vi.fn(async () => item("W-1", "backlog", "a", { title: "Their title", version: 2 })),
    });
    mount(client, scrumBoard, scrumItems);

    fireEvent.click(await screen.findByRole("button", { name: "Delete W-1" }));
    fireEvent.click(within(screen.getByRole("alertdialog")).getByRole("button", { name: "Delete" }));
    await within(screen.getByRole("alertdialog")).findByRole("alert");
    expect(screen.getByRole("alertdialog")).toHaveAccessibleDescription(/“Their title” will be deleted/);
    fireEvent.click(within(screen.getByRole("alertdialog")).getByRole("button", { name: "Delete" }));

    await waitFor(() => expect(deleteItem).toHaveBeenLastCalledWith("W-1", 2));
    await waitFor(() => expect(screen.queryByRole("alertdialog")).not.toBeInTheDocument());
    expect(cardsIn("Backlog")).toEqual(["W-2"]);
  });
});

describe("the Sprint tab's board", () => {
  it("shows a sprint's cards without a handle, Rename or Delete, as its note says", async () => {
    const client = fakeClient(scrum, scrumItems);
    act(() => {
      workspaceStore.getState().ingestSnapshot(
        toWorkspaceSnapshot({ workspace: { key: "W", name: "W", template: { key: "t", version: 1 }, readOnly: false }, boards: [scrumBoard], items: scrumItems }),
      );
      workspaceStore.getState().setActiveBoard("W");
    });
    render(
      <AppProviders>
        <ItemWritesProvider client={client} refresh={vi.fn()}>
          <BoardView onOpenIssue={() => {}} only={new Set(["W-1", "W-3"])} />
        </ItemWritesProvider>
      </AppProviders>,
    );
    await waitFor(() => expect(client.getConfiguration).toHaveBeenCalled());
    await tick(); // the workspace and its configuration have loaded: writes are known

    expect(screen.getAllByRole("button", { name: /^Story W-/ })).toHaveLength(2);
    expect(screen.queryByRole("button", { name: /^(Move|Rename|Delete) W-/ })).not.toBeInTheDocument();
  });
});

describe("a read-only workspace", () => {
  it("shows no handle, Rename or Delete", async () => {
    const client = fakeClient(scrum, scrumItems, {}, true);
    mount(client, scrumBoard, scrumItems);
    await waitFor(() => expect(client.getWorkspace).toHaveBeenCalled());
    await tick(); // the workspace and its configuration have loaded: writes are known

    expect(screen.getAllByRole("button", { name: /^Story W-/ })).toHaveLength(4);
    expect(screen.queryByRole("button", { name: /^(Move|Rename|Delete) W-/ })).not.toBeInTheDocument();
  });
});
