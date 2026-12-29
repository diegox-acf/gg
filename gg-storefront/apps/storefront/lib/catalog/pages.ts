/** One page of a listing. An empty `next` means it is the last one. */
export interface Page<T> {
  items: T[];
  next: string;
}

/** Reads a whole listing, one page at a time. */
export async function collectPages<T>(
  fetchPage: (token: string) => Promise<Page<T>>,
): Promise<T[]> {
  const all: T[] = [];
  let token = "";
  do {
    const { items, next } = await fetchPage(token);
    all.push(...items);
    if (next && next === token) throw new Error("listing did not advance");
    token = next;
  } while (token);
  return all;
}
