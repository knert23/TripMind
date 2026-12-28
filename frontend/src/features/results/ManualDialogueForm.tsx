import { useId, useState } from 'react';
import type { FormEvent } from 'react';
import type { CriteriaDraft, StayType, TripCriteria } from '../planner/api';
import { useCityCatalog } from '../planner/cityCatalog';

const otherCity = '__other__';
const currencies = ['RUB', 'USD', 'EUR', 'TRY'];

export function ManualDialogueForm({ criteria, draft, disabled, prepare, changed, resolve }: {
  criteria?: TripCriteria;
  draft?: CriteriaDraft;
  disabled: boolean;
  prepare: (criteria: TripCriteria) => void;
  changed: () => void;
  resolve: (draft: CriteriaDraft) => void;
}) {
  const dateErrorId = useId();
  const { cities, loading, error: catalogError, retry, label: cityLabel } = useCityCatalog();
  const initial = draft ?? criteria;
  const [origin, setOrigin] = useState(initial?.originCityId ?? (draft?.originText ? otherCity : ''));
  const [destination, setDestination] = useState(initial?.destinationCityId ?? (draft?.destinationText ? otherCity : ''));
  const [originText, setOriginText] = useState(draft?.originText ?? '');
  const [destinationText, setDestinationText] = useState(draft?.destinationText ?? '');
  const [depart, setDepart] = useState(initial?.outboundDate ?? '');
  const [returning, setReturning] = useState(initial?.returnDate ?? '');
  const [adults, setAdults] = useState(String(initial?.adults ?? 2));
  const [amount, setAmount] = useState(String(initial?.budget?.amount ?? ''));
  const [currency, setCurrency] = useState(initial?.budget?.currency ?? 'RUB');
  const [stay, setStay] = useState<StayType | 'ANY'>(initial?.stayTypes?.length === 1 ? initial.stayTypes[0] : 'ANY');
  const [error, setError] = useState(false);
  const locations = [...new Set([initial?.originCityId, initial?.destinationCityId, ...cities.map(city => city.id)]
    .filter((id): id is string => Boolean(id)))];
  const money = [...new Set([currency, ...currencies])];
  const dateOrder = Boolean(depart && returning && returning <= depart);
  const onEdit = () => { setError(false); changed(); };

  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (disabled || dateOrder) return;
    const decimal = amount.replace(',', '.').trim();
    const validDate = (date: string) => /^\d{4}-\d{2}-\d{2}$/.test(date);
    const originName = originText.trim(), destinationName = destinationText.trim();
    const hasOrigin = origin === otherCity ? Boolean(originName) : locations.includes(origin);
    const hasDestination = destination === otherCity ? Boolean(destinationName) : locations.includes(destination);
    if (!hasOrigin || !hasDestination || (origin !== otherCity && origin === destination) || !validDate(depart) || !validDate(returning) ||
        !Number.isSafeInteger(Number(adults)) || Number(adults) < 1 || !/^\d+(?:\.\d{1,2})?$/.test(decimal) ||
        !(Number(decimal) > 0) || !Number.isSafeInteger(Math.round(Number(decimal) * 100))) {
      setError(true);
      return;
    }
    const parameters = {
      outboundDate: depart, returnDate: returning, adults: Number(adults), budget: { amount: Number(decimal), currency },
      stayTypes: stay === 'ANY' ? ['HOTEL', 'APARTMENT'] as StayType[] : [stay],
      ...(initial?.interests && { interests: initial.interests }),
    };
    if (origin === otherCity || destination === otherCity) {
      resolve({
        ...parameters,
        ...(origin === otherCity ? { originText: originName } : { originCityId: origin }),
        ...(destination === otherCity ? { destinationText: destinationName } : { destinationCityId: destination }),
      });
    } else {
      prepare({ ...parameters, originCityId: origin, destinationCityId: destination });
    }
  }

  return <section className="manual-dialogue" aria-label="Ручная форма">
    <h3>Ручная форма</h3>
    <p>Заполните условия. Выберите город из уже известных или укажите другой по названию. Подбор начнётся только после подтверждения.</p>
    {loading && <p role="status">Загружаем список городов…</p>}
    {catalogError && <p role="alert">Не удалось загрузить список городов. <button type="button" onClick={retry}>Повторить загрузку</button></p>}
    <form noValidate onSubmit={submit}>
      <fieldset disabled={disabled}>
        <legend>Условия для подбора</legend>
        <label>Город отправления
          <select value={origin} onChange={event => { setOrigin(event.currentTarget.value); onEdit(); }}>
            <option value="">Выберите город</option>
            {locations.map(id => <option value={id} key={id}>{cityLabel(id)}</option>)}
            <option value={otherCity}>Другой город</option>
          </select>
        </label>
        {origin === otherCity && <label>Название города отправления
          <input type="text" maxLength={120} value={originText} onChange={event => { setOriginText(event.currentTarget.value); onEdit(); }} />
        </label>}
        <label>Город назначения
          <select value={destination} onChange={event => { setDestination(event.currentTarget.value); onEdit(); }}>
            <option value="">Выберите город</option>
            {locations.map(id => <option value={id} key={id}>{cityLabel(id)}</option>)}
            <option value={otherCity}>Другой город</option>
          </select>
        </label>
        {destination === otherCity && <label>Название города назначения
          <input type="text" maxLength={120} value={destinationText} onChange={event => { setDestinationText(event.currentTarget.value); onEdit(); }} />
        </label>}
        <label>Дата вылета
          <input type="date" value={depart} onChange={event => { setDepart(event.currentTarget.value); onEdit(); }} />
        </label>
        {dateOrder && <p role="alert" className="search-error" id={dateErrorId}>Дата возвращения должна быть позже даты вылета.</p>}
        <label>Дата возвращения
          <input type="date" value={returning} aria-invalid={dateOrder || undefined} aria-describedby={dateOrder ? dateErrorId : undefined}
            onChange={event => { setReturning(event.currentTarget.value); onEdit(); }} />
        </label>
        <label>Взрослые
          <input type="number" min={1} value={adults} onChange={event => { setAdults(event.currentTarget.value); onEdit(); }} />
        </label>
        <label>Общий бюджет
          <input inputMode="decimal" maxLength={22} value={amount} onChange={event => { setAmount(event.currentTarget.value); onEdit(); }} />
        </label>
        <label>Валюта
          <select value={currency} onChange={event => { setCurrency(event.currentTarget.value); onEdit(); }}>
            {money.map(code => <option key={code}>{code}</option>)}
          </select>
        </label>
        <label>Тип жилья
          <select value={stay} onChange={event => { setStay(event.currentTarget.value as typeof stay); onEdit(); }}>
            <option value="ANY">Любое</option><option value="HOTEL">Отель</option><option value="APARTMENT">Квартира</option>
          </select>
        </label>
        {error && <p role="alert" className="search-error">Выберите два разных города, верные даты, взрослых и положительный бюджет.</p>}
        <button className="button secondary" type="submit" disabled={dateOrder || disabled}>Проверить ручные условия</button>
      </fieldset>
    </form>
  </section>;
}
