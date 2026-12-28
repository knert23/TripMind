import { api } from '../../shared/api/http';
import { profileId } from '../profile/api';
import type { SavedTrip } from '../profile/api';

export interface BookmarkIntent {
  conversationId: string;
  searchId: string;
  optionId: string;
}

export function bookmarkIntent(value: unknown): BookmarkIntent | undefined {
  if (!value || typeof value !== 'object') return;
  const { conversationId, searchId, optionId } = value as Partial<BookmarkIntent>;
  if (profileId(conversationId ?? null) && profileId(searchId ?? null) && profileId(optionId ?? null)) {
    return { conversationId: conversationId!, searchId: searchId!, optionId: optionId! };
  }
}

export function bookmarkReturn(intent: BookmarkIntent) {
  return '/results/' + intent.searchId;
}

export function savedResultPath(trip: SavedTrip) {
  return '/results/' + trip.sourceSearchId + '?' + new URLSearchParams({ trip: trip.id });
}

export async function saveTrip(intent: BookmarkIntent, signal?: AbortSignal) {
  const result = await api.request<SavedTrip>('/trips', {
    method: 'POST',
    body: { searchId: intent.searchId, optionId: intent.optionId },
    signal,
  });
  if (result.conversationId !== intent.conversationId || result.sourceSearchId !== intent.searchId ||
      result.sourceOptionId !== intent.optionId || result.option.id !== intent.optionId || !profileId(result.id)) {
    throw new Error('Сервер вернул другую поездку.');
  }
  return result;
}
