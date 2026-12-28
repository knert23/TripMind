import { useEffect, useState } from 'react';
import { ApiError } from '../../shared/api/http';
import { getSearch } from './api';
import type { SearchResult } from './api';

type Snapshot = {
  searchId: string;
  data?: SearchResult;
  error?: string;
  missing?: boolean;
  reconnecting?: boolean;
};

const retryDelay = 1000;
const statusRequestTimeout = 20_000;
const maxRetryDelay = 10_000;

function retryable(problem: unknown, timedOut: boolean) {
  if (timedOut) return true;
  if (problem instanceof ApiError) return [408, 425, 429].includes(problem.status) || problem.status >= 500;
  // Fetch/network and invalid transient JSON (e.g. reverse proxy error page).
  return problem instanceof TypeError || problem instanceof SyntaxError;
}

export function useSearchStatus(searchId: string) {
  const [snapshot, setSnapshot] = useState<Snapshot>({ searchId });
  const [attempt, setAttempt] = useState(0);
  useEffect(() => {
    let stopped = false;
    let timer: ReturnType<typeof setTimeout> | undefined;
    let deadline: ReturnType<typeof setTimeout> | undefined;
    let current: AbortController | undefined;
    let failures = 0;

    function schedule(delay: number) {
      if (!stopped) timer = setTimeout(() => { void poll(); }, delay);
    }

    async function poll() {
      if (stopped) return;
      const controller = new AbortController();
      current = controller;
      let timedOut = false;
      // A status GET is independent of the server's provider request deadline.
      // A hung status response must not permanently stop observing the existing job.
      deadline = setTimeout(() => {
        timedOut = true;
        controller.abort();
      }, statusRequestTimeout);

      try {
        const result = await getSearch(searchId, controller.signal);
        if (stopped) return;
        failures = 0;
        setSnapshot({ searchId, data: result });
        if (result.status === 'PENDING' || result.status === 'RUNNING') {
          schedule(retryDelay);
        }
      } catch (problem) {
        if (stopped) return;
        if (retryable(problem, timedOut)) {
          failures++;
          setSnapshot(previous => ({
            searchId, data: previous.searchId === searchId ? previous.data : undefined, reconnecting: true,
          }));
          schedule(Math.min(maxRetryDelay, retryDelay * 2 ** Math.min(failures, 4)));
        } else {
          const unavailable = problem instanceof ApiError && [401, 403, 404].includes(problem.status);
          setSnapshot(previous => ({
            searchId, data: previous.searchId === searchId ? previous.data : undefined,
            error: unavailable ? 'Подбор не найден или больше недоступен в этой сессии.' : 'Не удалось получить состояние подбора.',
            missing: problem instanceof ApiError && problem.status === 404,
          }));
        }
      } finally {
        if (deadline !== undefined) clearTimeout(deadline);
        deadline = undefined;
        if (current === controller) current = undefined;
      }
    }

    void poll();
    return () => {
      stopped = true;
      if (timer !== undefined) clearTimeout(timer);
      if (deadline !== undefined) clearTimeout(deadline);
      current?.abort();
    };
  }, [searchId, attempt]);

  return {
    ...(snapshot.searchId === searchId ? snapshot : { searchId }),
    retry: () => {
      setSnapshot(previous => ({ ...previous, error: undefined, missing: undefined, reconnecting: undefined }));
      setAttempt(value => value + 1);
    },
  };
}
