import { useEffect, useState } from 'react';
import { Link, useParams, useSearchParams } from 'react-router';
import { loadDemoOptions } from '../shared/api/demo';
import { LiveResults } from '../features/results/LiveResults';
import { ConversationOnly } from '../features/results/ConversationOnly';
import { profileId } from '../features/profile/api';
import type { DemoFlight, DemoOption, DemoOptions } from '../shared/api/demo';

type DemoState = { status: 'loading' | 'error' } | { status: 'ready'; data: DemoOptions };

function formatMoney(amount: number, currency: string) {
  return new Intl.NumberFormat('ru-RU', {
    style: 'currency', currency, minimumFractionDigits: 0, maximumFractionDigits: 2,
  }).format(amount);
}

function formatDate(value: string) {
  // В демо даты календарные. UTC здесь предотвращает сдвиг даты в браузере.
  return new Intl.DateTimeFormat('ru-RU', { dateStyle: 'long', timeZone: 'UTC' }).format(new Date(value));
}

function formatSchedule(flight: DemoFlight) {
  const departureClock = flight.departure.slice(11, 16);
  const arrivalClock = flight.arrival.slice(11, 16);
  const arrivalDay = flight.arrival.slice(0, 10);
  if (flight.departure.slice(0, 10) !== arrivalDay) return departureClock + ' → ' + arrivalClock + ' (' + formatDate(arrivalDay) + ')';
  return departureClock + ' → ' + arrivalClock;
}

function OptionCard({ option }: { option: DemoOption }) {
  const { price, stay, outbound, inbound } = option;
  return <article className="option-card" data-testid="demo-option">
    <h2>{option.title}</h2>
    <p className="option-price">{formatMoney(price.total, price.currency)}</p>
    <p className="muted">Перелёт {formatMoney(price.roundTrip, price.currency)} · жильё {formatMoney(price.stay, price.currency)}</p>
    <div className="option-detail">
      <p><strong>Туда · {outbound.number} · {outbound.from} → {outbound.to}</strong><br />{formatSchedule(outbound)}</p>
      <p><strong>Обратно · {inbound.number} · {inbound.from} → {inbound.to}</strong><br />{formatSchedule(inbound)}</p>
      <p><strong>{stay.name}</strong><br />{stay.source}{stay.rating ? ' · ' + stay.rating : ''}</p>
    </div>
    <Link className="button secondary" to="/walk">Прогулка по Старому городу</Link>
  </article>;
}

function DemoResults() {
  const [state, setState] = useState<DemoState>({ status: 'loading' });
  const [attempt, setAttempt] = useState(0);

  useEffect(() => {
    const request = new AbortController();
    void loadDemoOptions(request.signal).then(
      (data) => { if (!request.signal.aborted) setState({ status: 'ready', data }); },
      () => { if (!request.signal.aborted) setState({ status: 'error' }); },
    );
    return () => request.abort();
  }, [attempt]);

  return <>
    {state.status === 'loading' && <p role="status" className="muted">Загружаем демоподбор…</p>}
    {state.status === 'error' && <div className="notice">
      <p role="alert">Не удалось загрузить демоподбор. Проверьте, запущен ли сервер TripMind.</p>
      <button className="button secondary" type="button" onClick={() => {
        setState({ status: 'loading' }); setAttempt((n) => n + 1);
      }}>Повторить</button>
    </div>}
    {state.status === 'ready' && <>
      <p className="subtitle">Москва → Стамбул · {state.data.adults} взрослых · цены на {formatDate(state.data.checkedOn)}</p>
      {state.data.options.length === 0
        ? <p className="muted">Демоварианты не найдены.</p>
        : <section className="cards" aria-label="Варианты поездки">
            {state.data.options.map(option => <OptionCard key={option.id} option={option} />)}
          </section>}
      <p className="note">Суммы за группу. Питание, трансферы и входные билеты не включены.</p>
    </>}
  </>;
}

export function Results() {
  const { searchId } = useParams();
  const [params] = useSearchParams();
  const conversationId = params.get('conversation');
  return <div className="page">
    <Link className="back" to="/">← К планированию</Link>
    <h1>Варианты поездки</h1>
    {searchId
      ? <LiveResults key={searchId} searchId={searchId} />
      : profileId(conversationId) ? <ConversationOnly key={conversationId} conversationId={conversationId} /> : <DemoResults />}
  </div>;
}
