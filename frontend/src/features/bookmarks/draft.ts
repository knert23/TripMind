// Черновик только в памяти этой вкладки на время гостевого входа.
// Не включаем в URL, history.state, sessionStorage или localStorage.
let transferDraft: { searchId: string; conversationId: string; text: string; expiresAt: number } | undefined;

export function keepBookmarkDraft(searchId: string, conversationId: string, text: string) {
  transferDraft = text ? { searchId, conversationId, text, expiresAt: Date.now() + 10 * 60_000 } : undefined;
}

export function readBookmarkDraft(searchId: string, conversationId: string) {
  if (transferDraft && transferDraft.expiresAt <= Date.now()) transferDraft = undefined;
  return transferDraft?.searchId === searchId && transferDraft.conversationId === conversationId
    ? transferDraft.text : '';
}

export function clearBookmarkDraft(searchId: string, conversationId: string) {
  if (transferDraft?.searchId === searchId && transferDraft.conversationId === conversationId) transferDraft = undefined;
}
