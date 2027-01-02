// Any origin works: it only shows whether a value stays on the page's own site.
const BASE = "http://app.invalid";

/**
 * Where to go after signing in. The value comes from the address bar, so only a path inside this
 * app is accepted; anything else becomes the home page.
 */
export function safeRedirectPath(value: string | null | undefined): string {
  if (!value?.startsWith("/") || !URL.canParse(value, BASE)) return "/";
  const url = new URL(value, BASE);
  // A path starting with "//" would be read as another host the next time it is used.
  if (url.origin !== BASE || url.pathname.startsWith("//")) return "/";
  return url.pathname + url.search + url.hash;
}
