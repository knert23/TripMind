import type { SearchResult } from './api';

type Entry = { id: string; original: SearchResult; owner: string; expiresAt: number };

// Только память вкладки: не храним личную выдачу в URL, history.state или Web Storage.
let last: Entry | undefined;

export function keepPreviousSearch(newId: string, original: SearchResult, owner: string) {
  if (newId === original.id) return;
  last = { id: newId, original, owner, expiresAt: Date.now() + 10 * 60_000 };
}

export function currentPreviousSearch(newId: string, owner?: string) {
  if (last && last.expiresAt <= Date.now()) last = undefined;
  return last?.id === newId && last.owner === owner ? last.original : undefined;
}
