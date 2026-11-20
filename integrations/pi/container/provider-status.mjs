// Local diagnostic candidate; intentionally not wired into the deployed entrypoint.
// Never reads headers, URLs, bodies or error messages. One bounded latest snapshot.
export function providerStatusProbe() {
  let status = null;
  let source = 'unknown';
  const observe = (value, origin) => {
    if (Number.isInteger(value) && value >= 100 && value <= 599) {
      status = value;
      source = origin;
    }
  };
  return {
    onResponse(response) { observe(response?.status, 'provider_callback'); },
    wrapFetch(fetchImpl) {
      return async (...args) => {
        // A later retry with no response must not inherit an earlier request's status.
        status = null;
        source = 'unknown';
        // A rejected fetch is rethrown unchanged, without inventing a status.
        const response = await fetchImpl(...args);
        observe(response.status, 'fetch_response');
        return response;
      };
    },
    snapshot() { return { status, source }; },
  };
}
