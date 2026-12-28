import { useDialogue } from './useDialogue';
import { SearchClarification } from './SearchClarification';

export function ConversationOnly({ conversationId }: { conversationId: string }) {
  const dialogue = useDialogue(conversationId);
  if (dialogue.error && !dialogue.data) return <div className="notice">
    <p role="alert">Диалог не найден или больше недоступен в этой сессии.</p>
    <button type="button" className="button secondary" onClick={dialogue.retry}>Повторить</button>
  </div>;
  if (!dialogue.data) return <p role="status">Загружаем диалог…</p>;
  return <SearchClarification conversationId={conversationId} criteria={dialogue.data.criteria} dialogue={dialogue} />;
}
