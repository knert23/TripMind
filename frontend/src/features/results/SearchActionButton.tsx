import { useEffect, useRef, useState } from 'react';
import { useNavigate } from 'react-router';
import { ApiError } from '../../shared/api/http';
import type { AcceptedSearch } from './api';
import './results.css';

export function SearchActionButton({
  execute, label, retryLabel, previousSearchId, previousOnEmpty, onBusyChange, onAccepted,
}: {
  execute: (key: string, signal: AbortSignal) => Promise<AcceptedSearch>;
  label: string;
  retryLabel: string;
  previousSearchId?: string;
  previousOnEmpty?: boolean;
  onAccepted?: (id: string) => void;
  onBusyChange?: (busy: boolean) => void;
}) {
  const navigate = useNavigate();
  const [pending, setPending] = useState(false);
  const [failure, setFailure] = useState('');
  const key = useRef<string | undefined>(undefined);
  const request = useRef<AbortController | undefined>(undefined);

  useEffect(() => () => { request.current?.abort(); }, []);

  async function start() {
    if (request.current) return;
    const controller = new AbortController();
    request.current = controller;
    key.current ??= crypto.randomUUID();
    setPending(true);
    onBusyChange?.(true);
    setFailure('');
    try {
      const accepted = await execute(key.current, controller.signal);
      if (!controller.signal.aborted) {
        onAccepted?.(accepted.id);
        void navigate('/results/' + accepted.id, {
          state: previousSearchId === accepted.id ? undefined : { previousSearchId, previousOnEmpty },
        });
      }
    } catch (problem) {
      if (controller.signal.aborted) return;
      if (problem instanceof ApiError && problem.problem && [400, 401, 404, 409].includes(problem.status)) {
        setFailure(problem.problem.message + ' При необходимости проверьте условия.');
      } else {
        setFailure('Не удалось подтвердить запуск. Повторите попытку: это не создаст второй подбор.');
      }
    } finally {
      if (request.current === controller) {
        request.current = undefined;
        if (!controller.signal.aborted) {
          setPending(false);
          onBusyChange?.(false);
        }
      }
    }
  }

  return <div className="search-confirmation">
    <button className="button primary" type="button" disabled={pending} onClick={() => { void start(); }}>
      {pending ? 'Отправляем…' : failure ? retryLabel : label}
    </button>
    {failure && <p className="search-error" role="alert">{failure}</p>}
  </div>;
}
