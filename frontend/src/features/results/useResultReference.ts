import { useEffect, useState } from 'react';
import { useSearchParams } from 'react-router';
import { getConversation, getTrip, profileId } from '../profile/api';
import type { SavedTrip } from '../profile/api';
import type { SearchResult } from './api';

export type ResultReference = { kind: 'trip'; id: string; trip: SavedTrip } |
  { kind: 'conversation'; id: string; snapshot?: SearchResult };

type Resource = { key: string; value?: ResultReference; error?: boolean };

export function useResultReference(searchId: string, ownerId?: string) {
  const [params] = useSearchParams();
  const trip = params.get('trip');
  const conversation = params.get('conversation');
  const kind = trip !== null ? 'trip' : 'conversation';
  const identifier = trip ?? conversation;
  const requested = identifier !== null;
  const key = ownerId && profileId(identifier) ? ownerId + '/' + searchId + '/' + kind + '/' + identifier : undefined;
  const [state, setState] = useState<Resource>();

  useEffect(() => {
    if (!key || !identifier) return;
    const abort = new AbortController();
    const read = async (): Promise<ResultReference> => {
      if (kind === 'trip') {
        const value = await getTrip(identifier, abort.signal);
        if (value.sourceSearchId !== searchId || value.sourceOptionId !== value.option.id) {
          throw new Error('Закладка относится к другой выдаче.');
        }
        return { kind, id: identifier, trip: value };
      }
      const value = await getConversation(identifier, abort.signal);
      if (value.summary.id !== identifier) throw new Error('Диалог не совпал с запросом.');
      return { kind, id: identifier, snapshot: value.searches.find(item =>
        item.id === searchId && item.conversationId === identifier) };
    };
    void read().then(
      value => { if (!abort.signal.aborted) setState({ key, value }); },
      () => { if (!abort.signal.aborted) setState({ key, error: true }); },
    );
    return () => abort.abort();
  }, [identifier, key, kind, searchId]);

  return {
    requested,
    private: requested && !ownerId,
    error: requested && (!profileId(identifier) || (state?.key === key && state?.error)),
    value: state?.key === key ? state?.value : undefined,
    loading: Boolean(key && state?.key !== key),
  };
}
