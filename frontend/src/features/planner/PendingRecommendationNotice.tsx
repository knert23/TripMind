import type { PendingRecommendation, RecommendationStatus } from './api';

const labels: Record<RecommendationStatus, string> = {
  GEO_TIMEOUT: 'Географический сервис не ответил вовремя.',
  GEO_UNAVAILABLE: 'Географический сервис сейчас недоступен.',
  GEO_NO_MATCH: 'Не удалось подтвердить город по географическим данным.',
  GEO_AMBIGUOUS: 'Найдено несколько возможных городов.',
  GEO_INVALID: 'Не удалось подтвердить город по географическим данным.',
  GEO_COUNTRY_MISMATCH: 'Не удалось подтвердить принадлежность города выбранной стране.',
  INVALID_HINT: 'Не удалось надёжно определить это место.',
  SEARCH_TIMEOUT: 'Сервис проверки аэропортов не ответил вовремя.',
  SEARCH_UNAVAILABLE: 'Сервис проверки аэропортов сейчас недоступен.',
  SEARCH_RATE_LIMIT: 'Сервис проверки аэропортов ограничил число обращений.',
  SEARCH_MISMATCH: 'Не удалось подтвердить аэропорты этого города.',
  REGISTRY_REJECTED: 'Не удалось сохранить проверенные данные города.',
};
export const retryRecommendationText = 'повтори проверку';

function countryName(code: string) {
  try { return new Intl.DisplayNames(['ru'], { type: 'region' }).of(code) ?? code; }
  catch { return code; }
}

export function PendingRecommendationNotice({ recommendation, busy, retry }: {
  recommendation: PendingRecommendation;
  busy: boolean;
  retry: () => void;
}) {
  const mayRetry = recommendation.retryable === true;
  return <section className="notice pending-recommendation" aria-label="Рекомендация города">
    <h3>Рекомендация: {recommendation.city}, {countryName(recommendation.countryCode)}</h3>
    <p><strong>Город не подтверждён.</strong> {labels[recommendation.status] ?? 'Проверка не завершена.'}</p>
    {recommendation.reason && <p>{recommendation.reason}</p>}
    <p>Это предложение, не подтверждённый маршрут. Подбор не запущен.</p>
    {mayRetry && <button type="button" className="button secondary" disabled={busy} onClick={retry}>
      Повторить проверку города
    </button>}
  </section>;
}
