import { useEffect, useRef, useState } from 'react';
import { useNavigate } from 'react-router';
import { useSession } from '../auth/session';
import { getTrips } from '../profile/api';
import type { SavedTrip } from '../profile/api';
import { saveTrip } from './api';
import type { BookmarkIntent } from './api';
import { keepBookmarkDraft } from './draft';

type Saved = { ownerId: string; trips?: SavedTrip[]; error?: boolean };

export function useBookmarks(searchId: string) {
  const { session } = useSession();
  const navigate = useNavigate();
  const ownerId = session.status === 'member' ? session.profile.id : undefined;
  const [state, setState] = useState<Saved>();
  const [attempt, setAttempt] = useState(0);
  const [busy, setBusy] = useState<string>();
  const [saveError, setSaveError] = useState<{ ownerId: string; message: string }>();
  const writing = useRef<AbortController | undefined>(undefined);

  useEffect(() => {
    if (!ownerId) return;
    const controller = new AbortController();
    void getTrips(controller.signal).then(
      trips => { if (!controller.signal.aborted) setState({ ownerId, trips }); },
      () => { if (!controller.signal.aborted) setState({ ownerId, error: true }); },
    );
    return () => controller.abort();
  }, [ownerId, attempt]);

  useEffect(() => () => { writing.current?.abort(); }, [ownerId]);
  const current = ownerId && state?.ownerId === ownerId ? state : undefined;
  const currentError = saveError?.ownerId === ownerId ? saveError?.message : undefined;

  async function choose(intent: BookmarkIntent, draft: string) {
    if (intent.searchId !== searchId || writing.current) return;
    if (session.status === 'guest') {
      keepBookmarkDraft(searchId, intent.conversationId, draft);
      void navigate('/login', { state: { bookmarkIntent: intent } });
      return;
    }
    if (!ownerId || !current?.trips || current.trips.some(trip =>
      trip.sourceSearchId === searchId && trip.sourceOptionId === intent.optionId)) return;
    const controller = new AbortController();
    writing.current = controller;
    setBusy(intent.optionId);
    setSaveError(undefined);
    try {
      const saved = await saveTrip(intent, controller.signal);
      if (!controller.signal.aborted) setState(previous => {
        if (previous?.ownerId !== ownerId || !previous.trips) return previous;
        return { ownerId, trips: [...previous.trips.filter(trip => trip.id !== saved.id), saved] };
      });
    } catch {
      if (!controller.signal.aborted) setSaveError({ ownerId, message: 'Не удалось сохранить вариант. Повторите попытку.' });
    } finally {
      if (writing.current === controller) {
        writing.current = undefined;
        setBusy(undefined);
      }
    }
  }

  return {
    choose,
    trips: current?.trips,
    listFailed: current?.error === true,
    canChoose: session.status === 'guest' || Boolean(current?.trips),
    member: Boolean(ownerId),
    ownerId,
    busy,
    error: currentError,
    reload: () => { setState(undefined); setAttempt(value => value + 1); },
  };
}
