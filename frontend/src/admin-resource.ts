import { useEffect, useRef, useState } from "react";
import type { AdminApi } from "./admin-api";

export function useResource<T>(api: AdminApi, path: string | null) {
  const [data, setData] = useState<T | null>(null);
  const [dataPath, setDataPath] = useState<string | null>(path);
  const [error, setError] = useState<unknown>(null);
  const [busy, setBusy] = useState(true);
  const [version, setVersion] = useState(0);
  const lastPath = useRef<string | null>(path);
  useEffect(() => {
    const controller = new AbortController();
    const samePath = lastPath.current === path;
    lastPath.current = path;
    setBusy(path !== null);setError(null);
    if (!samePath || path === null) { setData(null);setDataPath(path); }
    if (path === null) { setBusy(false);return () => controller.abort(); }
    api<T>(path, { signal: controller.signal })
      .then(value => { if (!controller.signal.aborted) setData(value); })
      .catch(reason => { if (!controller.signal.aborted) setError(reason); })
      .finally(() => { if (!controller.signal.aborted) setBusy(false); });
    return () => controller.abort();
  }, [api, path, version]);
  return { data: dataPath === path ? data : null, setData, error, busy, reload: () => setVersion(value => value + 1) };
}
