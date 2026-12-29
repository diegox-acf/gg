/** Reads a dollar amount as integer cents, or null if it isn't a price. */
export function parsePriceCents(text: string): number | null {
  const match = /^(\d*)(?:\.(\d{1,2}))?$/.exec(text.trim());
  if (!match) return null;
  const [, dollars = "", cents = ""] = match;
  if (!dollars && !cents) return null;
  const total = Number(dollars) * 100 + Number(cents.padEnd(2, "0"));
  return Number.isSafeInteger(total) ? total : null;
}
