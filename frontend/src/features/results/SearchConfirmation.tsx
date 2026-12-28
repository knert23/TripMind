import { confirmSearch } from './api';
import type { SearchConfirmationContext } from './api';
import { SearchActionButton } from './SearchActionButton';

export function SearchConfirmation({
  refresh, context, previousSearchId, onBusyChange, onAccepted,
}: {
  refresh?: boolean;
  context: SearchConfirmationContext;
  previousSearchId?: string;
  onBusyChange?: (busy: boolean) => void;
  onAccepted?: (id: string) => void;
}) {
  return <SearchActionButton
    execute={(key, signal) => confirmSearch(context, key, signal)}
    label={refresh ? "Запустить полный подбор заново" : "Подтвердить и запустить подбор"}
    retryLabel="Повторить запуск подбора"
    previousSearchId={previousSearchId}
    previousOnEmpty={Boolean(context.proposal.replan)}
    onAccepted={onAccepted}
    onBusyChange={onBusyChange}
  />;
}
