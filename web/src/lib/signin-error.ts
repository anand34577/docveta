const NAME = "docveta_signin_error";

/**
 * Why single sign-on failed, once. The server leaves it in a cookie: in the address, anyone
 * could make a link that puts their own words on the sign-in page.
 */
export function takeSignInError(): string {
  const raw = document.cookie.split("; ").find((c) => c.startsWith(NAME + "="))?.slice(NAME.length + 1);
  if (!raw) return "";
  document.cookie = `${NAME}=; path=/; max-age=0`;
  try {
    return decodeURIComponent(raw);
  } catch {
    return "";
  }
}
