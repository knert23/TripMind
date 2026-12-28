import { api } from '../../shared/api/http';
import type { SearchProposal, TripCriteria } from '../planner/api';

export type SearchState = 'PENDING' | 'RUNNING' | 'COMPLETED' | 'PARTIAL' | 'FAILED';

export interface SearchConfirmationContext {
  conversationId: string;
  proposalMessageId: string;
  proposal: SearchProposal;
}

export interface Money {
  amount: number;
  currency: string;
}

export interface FlightSegment {
  number: string;
  from: string;
  to: string;
  departure: string;
  arrival: string;
  departureTimeZone: string;
  arrivalTimeZone: string;
}

export interface SearchOption {
  id: string;
  title: string;
  outbound?: FlightSegment[];
  inbound?: FlightSegment[];
  stay?: {
    type: 'HOTEL' | 'APARTMENT';
    name: string;
    source: string;
    rating?: string;
    checkIn: string;
    checkOut: string;
    nights: number;
  };
  price: {
    status: 'COMPLETE' | 'PARTIAL';
    roundTrip?: Money;
    stay?: Money;
    originalRoundTrip?: Money;
    originalStay?: Money;
    total?: Money;
  };
  sources?: string[];
  reason?: string;
  checkedAt: string;
}

export interface SearchResult {
  id: string;
  conversationId: string;
  status: SearchState;
  criteria: TripCriteria;
  options: SearchOption[];
  warnings: Array<{ code: string; source: string; message: string }>;
  nearestTotal?: Money;
  createdAt: string;
  checkedAt?: string;
  sourceTripId?: string;
}

export interface AcceptedSearch {
  id: string;
  conversationId: string;
  status: 'PENDING' | 'RUNNING';
  statusUrl: string;
}

const uuid = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

async function startSearch(
  body: object, conversationId: string, idempotencyKey: string, signal?: AbortSignal, originalSearchId?: string,
) {
  const accepted = await api.request<AcceptedSearch>('/searches', { method: 'POST', idempotencyKey, signal, body });
  if (!uuid.test(accepted.id) || accepted.id === originalSearchId || accepted.conversationId !== conversationId ||
      !['PENDING', 'RUNNING'].includes(accepted.status) || accepted.statusUrl !== '/api/v1/searches/' + accepted.id) {
    throw new Error('Некорректное подтверждение запуска.');
  }
  return accepted;
}

export function confirmSearch(context: SearchConfirmationContext, idempotencyKey: string, signal?: AbortSignal) {
  const { conversationId, proposalMessageId, proposal } = context;
  return startSearch({
    mode: 'SEARCH', conversationId, proposalMessageId, criteria: proposal.criteria,
    ...(proposal.replan && { replan: proposal.replan }),
  }, conversationId, idempotencyKey, signal);
}

export function refreshTripPrices(
  trip: { id: string; conversationId: string; sourceSearchId: string },
  idempotencyKey: string, signal?: AbortSignal,
) {
  return startSearch({ mode: 'REFRESH_PRICES', savedTripId: trip.id }, trip.conversationId,
    idempotencyKey, signal, trip.sourceSearchId);
}

export function prepareManualSearch(conversationId: string, criteria: TripCriteria, key: string, signal?: AbortSignal) {
  return startSearch({ mode: 'SEARCH', conversationId, criteria }, conversationId, key, signal);
}

export function restartSearch(search: SearchResult, idempotencyKey: string, signal?: AbortSignal) {
  return startSearch({ mode: 'SEARCH', conversationId: search.conversationId, criteria: search.criteria },
    search.conversationId, idempotencyKey, signal, search.id);
}

export async function getSearch(searchId: string, signal: AbortSignal) {
  if (!uuid.test(searchId)) throw new Error('Неверный идентификатор подбора.');
  const search = await api.request<SearchResult>('/searches/' + encodeURIComponent(searchId), { signal, cache: 'no-store' });
  if (search.id !== searchId ||
      !['PENDING', 'RUNNING', 'COMPLETED', 'PARTIAL', 'FAILED'].includes(search.status)) {
    throw new Error('Некорректный ответ статуса.');
  }
  return search;
}
