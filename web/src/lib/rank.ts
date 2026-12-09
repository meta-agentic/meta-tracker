/**
 * Ranks: the ordering key of an item within its column.
 *
 * A rank is 1 to 128 digits and lower-case letters, compared character by
 * character (the server's rule: these characters sort the same under every
 * collation). A drag writes one row, the moved item, so the client computes a
 * rank that sorts strictly between the two cards it lands between.
 *
 * The ranks are read as base-36 fractions: "i" is 0.5, "1" is 1/36, and so on.
 * The midpoint of two fractions always exists, but two strings that read as
 * the same fraction ("1" and "10") have nothing between them: that, a tie, or a
 * neighbour that is not a rank at all, answers null, and the caller sends the
 * move without a rank.
 */

export const RANK_DIGITS = "0123456789abcdefghijklmnopqrstuvwxyz";

export const RANK_MAX_LENGTH = 128;

const RANK = /^[0-9a-z]{1,128}$/;

export function isRank(value: string): boolean {
  return RANK.test(value);
}

/**
 * A rank strictly after `before` and strictly before `after`; null for either
 * end of the column. Null when no such rank exists, or none fits in
 * {@link RANK_MAX_LENGTH} characters. The answer never ends in "0", so there
 * is always room below it for a later drop.
 */
export function rankBetween(before: string | null, after: string | null): string | null {
  if ((before !== null && !isRank(before)) || (after !== null && !isRank(after))) return null;
  if (before !== null && after !== null && before >= after) return null;
  const rank = midpoint(before ?? "", after);
  return rank !== null && rank.length <= RANK_MAX_LENGTH ? rank : null;
}

/** A string strictly between `a` ("" is the lowest) and `b` (null is past the highest). */
function midpoint(a: string, b: string | null): string | null {
  if (b !== null) {
    // A shared prefix, reading a missing digit of `a` as "0", carries over unchanged.
    let n = 0;
    while (n < b.length && (a[n] ?? "0") === b[n]) n += 1;
    // `b` is `a` followed by zeros: the same fraction, so nothing lies between.
    if (n === b.length) return null;
    if (n > 0) {
      const rest = midpoint(a.slice(n), b.slice(n));
      return rest === null ? null : b.slice(0, n) + rest;
    }
  }
  const low = a.length > 0 ? RANK_DIGITS.indexOf(a[0]) : 0;
  const high = b !== null ? RANK_DIGITS.indexOf(b[0]) : RANK_DIGITS.length;
  if (high - low > 1) return RANK_DIGITS[Math.round((low + high) / 2)];
  // Adjacent first digits. A longer `b` leaves its first digit alone between them.
  if (b !== null && b.length > 1) return b[0];
  const rest = midpoint(a.slice(1), null);
  return rest === null ? null : RANK_DIGITS[low] + rest;
}
