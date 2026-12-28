import { api } from '../../shared/api/http';

export type Position = [number, number];
export type Geometry = { type: 'LineString'; coordinates: Position[] } |
  { type: 'MultiLineString'; coordinates: Position[][] };
export interface WalkStop { index: number; placeId: string; name: string; position: Position; description?: string }
export interface WeatherDay {
  date: string;
  minCelsius: number;
  maxCelsius: number;
  precipitationProbability?: number;
  description?: string;
}
export interface WalkData {
  id: string;
  optionId: string;
  stops: WalkStop[];
  distanceMeters?: number;
  walkingSeconds?: number;
  geometry?: Geometry;
  weather: WeatherDay[];
  warnings: Array<{ code: string; source: string; message: string }>;
}

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
export const walkId = (value?: string | null): value is string => typeof value === 'string' && UUID.test(value);

export function savedWalkPath(trip: { id: string; sourceSearchId: string; sourceOptionId: string }) {
  return '/walk/' + trip.sourceSearchId + '/' + trip.sourceOptionId + '?trip=' + trip.id;
}
export function walkReturnPath(searchId: string, optionId?: string, tripId?: string | null) {
  return '/results/' + searchId + (walkId(tripId) ? '?trip=' + tripId : '') +
    (walkId(optionId) ? '#search-option-' + optionId : '');
}

export async function getLiveWalk(searchId: string, optionId: string, signal: AbortSignal) {
  if (!walkId(searchId) || !walkId(optionId)) throw new Error('Некорректный маршрут.');
  const walk = await api.request<WalkData>('/searches/' + searchId + '/options/' + optionId + '/walks', {
    method: 'POST', signal,
  });
  return verify(walk, optionId);
}

export async function getSavedWalk(tripId: string, searchId: string, optionId: string, signal: AbortSignal) {
  if (!walkId(tripId) || !walkId(searchId) || !walkId(optionId)) throw new Error('Некорректный маршрут.');
  const trip = await api.request<{
    id: string; sourceSearchId: string; sourceOptionId: string; walk?: WalkData;
  }>('/trips/' + tripId, { signal });
  if (trip.id !== tripId || trip.sourceSearchId !== searchId || trip.sourceOptionId !== optionId) {
    throw new Error('Поездка относится к другому варианту.');
  }
  return trip.walk ? verify(trip.walk, optionId) : null;
}

function verify(walk: WalkData, optionId: string) {
  if (!walkId(walk?.id) || walk.optionId !== optionId || !Array.isArray(walk.stops) || !Array.isArray(walk.weather) ||
      !Array.isArray(walk.warnings)) throw new Error('Маршрут не соответствует ответу сервера.');
  return walk;
}
