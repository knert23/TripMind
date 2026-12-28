import { createContext, useCallback, useContext, useEffect, useRef, useState, type ReactNode } from 'react';
import { api } from '../../shared/api/http';
import type { PlannerResponse } from './api';

export interface CatalogCity {
  id: string;
  name: string;
  countryCode: string;
}

interface CityCatalog {
  cities: CatalogCity[];
  loading: boolean;
  error: boolean;
  retry: () => void;
  label: (id: string, knownText?: string) => string;
  ensureKnown: (...ids: Array<string | undefined>) => void;
  observeReply: (reply: PlannerResponse) => void;
}

const Context = createContext<CityCatalog>({
  cities: [], loading: false, error: false, retry: () => {},
  label: (id, knownText) => knownText || id,
  ensureKnown: () => {}, observeReply: () => {},
});

export function CityCatalogProvider({ children }: { children: ReactNode }) {
  const [cities, setCities] = useState<CatalogCity[]>([]);
  const [hints, setHints] = useState<Record<string, string>>({});
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState(false);
  const [revision, setRevision] = useState(0);
  const known = useRef(new Set<string>());
  // Each missing canonical id is refreshed once unless the user retries.
  // Only registered cities returned by the catalog may populate the manual search select.
  const requested = useRef(new Set<string>());

  const ensureKnown = useCallback((...ids: Array<string | undefined>) => {
    const unknown = ids.filter((id): id is string => !!id && !known.current.has(id) && !requested.current.has(id));
    if (unknown.length === 0) return;
    unknown.forEach(id => requested.current.add(id));
    setRevision(n => n + 1);
  }, []);
  const retry = useCallback(() => {
    requested.current.clear();
    setRevision(n => n + 1);
  }, []);
  const observeReply = useCallback((reply: PlannerResponse) => {
    const choices = (reply.cityChoices ?? []).flatMap(group => group.cities);
    if (choices.length) setHints(previous => ({ ...previous, ...Object.fromEntries(choices.map(city => [city.id, city.name])) }));
    const ids = [reply.criteriaDraft?.originCityId, reply.criteriaDraft?.destinationCityId,
      reply.proposal?.criteria.originCityId, reply.proposal?.criteria.destinationCityId];
    // A new server reply can register an id that was unavailable in a previous GET.
    ids.forEach(id => { if (id && !known.current.has(id)) requested.current.delete(id); });
    ensureKnown(...ids);
  }, [ensureKnown]);

  useEffect(() => {
    const controller = new AbortController();
    setLoading(true);
    setError(false);
    void api.request<{ cities: CatalogCity[] }>('/places/cities', { signal: controller.signal, cache: 'no-store' })
      .then(result => {
        if (!controller.signal.aborted) {
          known.current = new Set(result.cities.map(city => city.id));
          setCities(result.cities);
        }
      }).catch(() => {
        if (!controller.signal.aborted) setError(true);
      }).finally(() => {
        if (!controller.signal.aborted) setLoading(false);
      });
    return () => controller.abort();
  }, [revision]);

  return <Context.Provider value={{
    cities, loading, error, retry, ensureKnown, observeReply,
    label: (id, knownText) => cities.find(city => city.id === id)?.name || hints[id] || knownText || id,
  }}>{children}</Context.Provider>;
}

export function useCityCatalog() {
  return useContext(Context);
}
