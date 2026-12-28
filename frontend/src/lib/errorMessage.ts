/** The server's own words for a failed request, or the fallback. */
export function errorMessage(err: unknown, fallback: string): string {
  const data = (err as { response?: { data?: { error?: string; message?: string } } })?.response?.data;
  return data?.message || data?.error || fallback;
}
