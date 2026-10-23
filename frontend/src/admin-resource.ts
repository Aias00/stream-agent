import { useEffect, useState } from "react";
import type { AdminApi } from "./admin-api";

export function useResource<T>(api: AdminApi, path: string | null) {
  const [data, setData] = useState<T | null>(null);
  const [error, setError] = useState<unknown>(null);
  const [busy, setBusy] = useState(true);
  const [version, setVersion] = useState(0);
  useEffect(() => {
    const controller = new AbortController();
    setBusy(true);setError(null);setData(null);
    if (path === null) { setBusy(false);return () => controller.abort(); }
    api<T>(path, { signal: controller.signal })
      .then(value => { if (!controller.signal.aborted) setData(value); })
      .catch(reason => { if (!controller.signal.aborted) setError(reason); })
      .finally(() => { if (!controller.signal.aborted) setBusy(false); });
    return () => controller.abort();
  }, [api, path, version]);
  return { data, setData, error, busy, reload: () => setVersion(value => value + 1) };
}
