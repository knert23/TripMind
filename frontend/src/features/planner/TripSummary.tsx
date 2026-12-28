import type { CriteriaDraft } from './api';
import { localDate } from '../results/format';
import { useCityCatalog } from './cityCatalog';

export function TripSummary({ draft }: { draft: CriteriaDraft }) {
  const { label } = useCityCatalog();
  const from = draft.originCityId ? label(draft.originCityId, draft.originText) : draft.originText ?? '';
  const to = draft.destinationCityId ? label(draft.destinationCityId, draft.destinationText) : draft.destinationText ?? '';
  const nights = draft.outboundDate && draft.returnDate
    ? (Date.parse(draft.returnDate) - Date.parse(draft.outboundDate)) / 86400000 : draft.durationNights;
  const labels = [
    draft.pendingRecommendation ? from && 'Из города ' + from : from && to ? from + ' → ' + to : from ? 'Из города ' + from : to && 'Куда · ' + to,
    draft.pendingRecommendation && to && 'Страна назначения · ' + to,
    draft.periodHint === 'NEW_YEAR' && !(draft.outboundDate && draft.returnDate) && 'На Новый год',
    draft.outboundDate && 'Вылет ' + localDate(draft.outboundDate),
    draft.returnDate && 'Обратно ' + localDate(draft.returnDate),
    nights && 'Ночей · ' + nights,
    draft.adults && 'Взрослых · ' + draft.adults,
    draft.budget && 'До ' + draft.budget.amount.toLocaleString('ru-RU') + ' ' + draft.budget.currency,
    draft.stayTypes?.length === 2 ? 'Отели и квартиры' : draft.stayTypes?.[0] === 'HOTEL' ? 'Отель' : draft.stayTypes?.[0] === 'APARTMENT' ? 'Квартира' : undefined,
    ...draft.interests ?? [],
  ].filter(Boolean);
  return <div className="trip-summary" aria-label="Условия поездки">
    {labels.map((label, i) => <span key={i}>{label}</span>)}
  </div>;
}

