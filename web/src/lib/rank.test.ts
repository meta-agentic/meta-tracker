import { isRank, rankBetween, RANK_MAX_LENGTH } from "./rank";

/** Neighbours with room between them: each case one pair, and the rank the helper picks. */
const BETWEEN: [string, string | null, string | null, string][] = [
  ["an empty column", null, null, "i"],
  ["after the last card", "a", null, "n"],
  ["after a last card on the top digit", "z", null, "zi"],
  ["before the first card", null, "a", "5"],
  ["before a first card that starts with zeros", null, "0000000012", "000000001"],
  ["between digits far apart", "1", "9", "5"],
  ["between adjacent digits", "1", "2", "1i"],
  ["between adjacent digits, the upper longer", "1", "2x", "2"],
  ["between zero-padded key ranks", "0000000012", "0000000013", "0000000012i"],
  ["between a rank and its extension", "a", "ab", "a6"],
  ["between a padded rank and the next digit", "10", "2", "1i"],
  ["after a rank ending in the top digit", "1z", "2", "1zi"],
];

/** Neighbours with nothing between them, or that are not ranks: the move goes without one. */
const NONE: [string, string | null, string | null][] = [
  ["a tie", "a", "a"],
  ["neighbours in the wrong order", "b", "a"],
  ["the same fraction, written longer", "1", "10"],
  ["the lowest rank as the first card", null, "0"],
  ["a neighbour with an upper-case letter", "A", null],
  ["a neighbour with a separator", null, "a-b"],
  ["an empty neighbour", "", null],
  ["a neighbour longer than a rank may be", "a".repeat(RANK_MAX_LENGTH + 1), null],
  ["a gap only a rank too long would fit", "a" + "z".repeat(RANK_MAX_LENGTH - 1), "b"],
];

describe("rankBetween", () => {
  it("has cases on both sides", () => {
    expect(BETWEEN.length).toBeGreaterThan(10);
    expect(NONE.length).toBeGreaterThan(5);
  });

  it.each(BETWEEN)("%s: %s .. %s gives %s", (_, before, after, expected) => {
    expect(rankBetween(before, after)).toBe(expected);
  });

  it.each(BETWEEN)("%s: the rank sorts strictly between its neighbours", (_, before, after) => {
    const rank = rankBetween(before, after)!;
    if (before !== null) expect(before < rank).toBe(true);
    if (after !== null) expect(rank < after).toBe(true);
  });

  it.each(BETWEEN)("%s: the rank is one the server accepts and never ends in 0", (_, before, after) => {
    const rank = rankBetween(before, after)!;
    expect(isRank(rank)).toBe(true);
    expect(rank.endsWith("0")).toBe(false);
  });

  it.each(NONE)("%s: %s .. %s gives none", (_, before, after) => {
    expect(rankBetween(before, after)).toBeNull();
  });

  it("keeps finding room when cards keep landing in the same gap", () => {
    // Each drop lands just above the card dropped before it: the gap halves every time.
    let after = "1";
    for (let drop = 0; drop < 60; drop += 1) {
      const rank = rankBetween("0", after)!;
      expect("0" < rank && rank < after).toBe(true);
      after = rank;
    }
    expect(after.length).toBeLessThanOrEqual(RANK_MAX_LENGTH);
  });
});
