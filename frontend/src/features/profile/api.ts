import { api } from '../../shared/api/http';
import type { ConversationMessage, CriteriaDraft, OptionReference, TripCriteria } from '../planner/api';
import type { SearchOption, SearchResult } from '../results/api';

export interface ConversationSummary {
  id: string;
  title: string;
  createdAt: string;
  lastMessageAt?: string;
  lastMessagePreview?: string;
}

export interface Conversation {
  summary: ConversationSummary;
  messages: ConversationMessage[];
  criteria?: TripCriteria;
  criteriaDraft?: CriteriaDraft;
  selectedOption?: OptionReference;
  latestSearchId?: string;
  searches: SearchResult[];
}

export interface SavedTrip {
  id: string;
  conversationId: string;
  sourceSearchId: string;
  sourceOptionId: string;
  conversationUrl: string;
  criteria: TripCriteria;
  option: SearchOption;
  walk?: { distanceMeters?: number; walkingSeconds?: number; stops: Array<{ name: string }> };
  savedAt: string;
}

export function profileId(value: string | null): value is string {
  return value !== null && /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(value);
}

function recordPath(collection: 'conversations' | 'trips', id: string) {
  if (!profileId(id)) throw new TypeError('Некорректный идентификатор.');
  return '/' + collection + '/' + id;
}

export const getTrips = (signal: AbortSignal) => api.request<SavedTrip[]>('/trips', { signal });
export const getHistory = (signal: AbortSignal) => api.request<ConversationSummary[]>('/conversations', { signal });
export const getTrip = (id: string, signal: AbortSignal) => api.request<SavedTrip>(recordPath('trips', id), { signal });
export const getConversation = (id: string, signal: AbortSignal) =>
  api.request<Conversation>(recordPath('conversations', id), { signal });
export const deleteTrip = (id: string, signal: AbortSignal) =>
  api.request<void>(recordPath('trips', id), { method: 'DELETE', signal });
