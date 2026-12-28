import { answerText, AgentCards } from '../planner/AgentTools';
import { useEffect, useRef, useState, type ReactNode } from 'react';
import { Link, useNavigate, useSearchParams } from 'react-router';
import type { FlightSegment, SearchOption } from '../results/api';
import { localDate, priceLabel, verificationTime } from '../results/format';
import { savedResultPath } from '../bookmarks/api';
import { RefreshTripPrices } from '../results/RefreshTripPrices';
import { ApiError } from '../../shared/api/http';
import { deleteTrip, getConversation, getHistory, getTrip, getTrips, profileId,
  type ConversationSummary, type SavedTrip } from './api';
import { savedWalkPath } from '../walk/api';
import './profile.css';

const timestamp = new Intl.DateTimeFormat('ru-RU', { dateStyle: 'medium', timeStyle: 'short' });

function changedAt(value: string) {
  return timestamp.format(new Date(value));
}

function tripUrl(id: string) {
  return '/profile?' + new URLSearchParams({ trip: id });
}
function conversationUrl(id: string, fromTrip?: string) {
  const query = new URLSearchParams({ conversation: id });
  if (fromTrip) query.set('fromTrip', fromTrip);
  return '/profile?' + query;
}

type ResourceState<T> = { status: 'loading' } | { status: 'ready'; data: T } | { status: 'error'; missing: boolean };

function Resource<T>({ load, children }: {
  load: (signal: AbortSignal) => Promise<T>;
  children: (data: T) => ReactNode;
}) {
  const [state, setState] = useState<ResourceState<T>>({ status: 'loading' });
  const [attempt, setAttempt] = useState(0);
  // Компонент имеет ключ выбранного ресурса: результат предыдущего экрана не появляется на новом.
  const loadRef = useRef(load);
  useEffect(() => {
    const request = new AbortController();
    void Promise.resolve().then(() => loadRef.current(request.signal)).then(
      data => { if (!request.signal.aborted) setState({ status: 'ready', data }); },
      error => { if (!request.signal.aborted) setState({ status: 'error',
        missing: error instanceof ApiError && error.status === 404 }); },
    );
    return () => request.abort();
  }, [attempt]);
  if (state.status === 'loading') return <p role="status">Загружаем…</p>;
  if (state.status === 'error') return <>
    <p role="alert">{state.missing ? 'Запись не найдена или недоступна.' : 'Не удалось загрузить данные.'}</p>
    {!state.missing && <button className="button secondary" onClick={() => {
      setState({ status: 'loading' }); setAttempt(value => value + 1);
    }}>Повторить</button>}
  </>;
  return children(state.data);
}

function Price({ option }: { option: SearchOption }) {
  const { price } = option;
  return <dl className="profile-list-data">
    <div><dt>Итого за группу</dt><dd>{price.total ? priceLabel(price.total) : 'Итог не подтверждён'}</dd></div>
    {(price.roundTrip ?? price.originalRoundTrip) && <div><dt>Перелёт</dt>
      <dd>{priceLabel((price.roundTrip ?? price.originalRoundTrip)!)}</dd></div>}
    {(price.stay ?? price.originalStay) && <div><dt>Жильё</dt>
      <dd>{priceLabel((price.stay ?? price.originalStay)!)}</dd></div>}
    <div><dt>Цена проверена</dt><dd><time dateTime={option.checkedAt}>{changedAt(option.checkedAt)}</time></dd></div>
  </dl>;
}

function SavedTripPrice({ trip }: { trip: SavedTrip }) {
  const { option, criteria } = trip;
  const { price } = option;
  const total = price.status === 'COMPLETE' ? price.total : undefined;
  // Allow a natural line break before the ISO currency code on narrow cards.
  const money = (part: NonNullable<typeof price.total>) => priceLabel(part).replace(/\s+([A-Z]{3})$/u, ' $1');
  const amount = (part?: typeof price.total) => part
    ? money(part) + (part.currency !== criteria.budget.currency ? ' (исходная валюта)' : '')
    : 'Нет полной цены';
  return <section className="saved-trip-price" aria-label="Стоимость поездки">
    <dl className="saved-price-overview">
      <div className="saved-price-total">
        <dt>Итого за группу</dt>
        <dd className={!total ? 'saved-price-unconfirmed' : undefined}>{total ? money(total) : 'Итог не подтверждён'}</dd>
      </div>
      <div className="saved-price-breakdown">
        <dt>Перелёт за группу</dt><dd>{amount(price.roundTrip ?? price.originalRoundTrip)}</dd>
      </div>
      <div className="saved-price-breakdown">
        <dt>Жильё за весь период</dt><dd>{amount(price.stay ?? price.originalStay)}</dd>
      </div>
    </dl>
    <div className="saved-price-meta">
      <p>Снимок от <time dateTime={trip.savedAt}>{verificationTime(trip.savedAt)}</time></p>
      <p>Цена проверена: <time dateTime={option.checkedAt}>{verificationTime(option.checkedAt)}</time></p>
      <p className="saved-price-warning">Цены могут измениться.</p>
    </div>
  </section>;
}

function LocalFlightTime({ label, value }: { label: string; value: string }) {
  return <div>
    <dt>{label}</dt>
    <dd><time dateTime={value}>
      <strong>{value.slice(11, 16)}</strong>
      <span>{localDate(value)}</span>
    </time></dd>
  </div>;
}

function Flights({ title, segments }: { title: string; segments?: FlightSegment[] }) {
  return <section className="saved-flight-leg" aria-label={title}>
    <h4>{title}</h4>
    {segments?.length ? <ul className="saved-flight-segments">{segments.map((segment, index) =>
      <li key={segment.number + '-' + index}>
        <p className="saved-flight-route"><strong>{segment.number} · {segment.from} → {segment.to}</strong></p>
        <dl className="saved-flight-times">
          <LocalFlightTime label="Вылет" value={segment.departure} />
          <LocalFlightTime label="Прилёт" value={segment.arrival} />
        </dl>
      </li>)}</ul> : <p className="muted">Данных о рейсе нет.</p>}
  </section>;
}

function SavedWalk({ trip }: { trip: SavedTrip }) {
  if (!trip.walk) return null;
  const { stops, distanceMeters, walkingSeconds } = trip.walk;
  const distance = typeof distanceMeters === 'number' && Number.isFinite(distanceMeters) && distanceMeters >= 0
    ? new Intl.NumberFormat('ru-RU', { maximumFractionDigits: 2 }).format(distanceMeters / 1000) + ' км' : undefined;
  const walking = typeof walkingSeconds === 'number' && Number.isFinite(walkingSeconds) && walkingSeconds >= 0
    ? Math.round(walkingSeconds / 60) + ' мин пешком' : undefined;
  const details = [distance, walking].filter(Boolean);
  return <section className="saved-walk" aria-label="Прогулка">
    <div className="saved-walk-heading">
      <div>
        <h3>Прогулка</h3>
        <p>Остановок: {stops.length}{details.length > 0 && ' · ' + details.join(' · ')}</p>
      </div>
      <Link className="button secondary" to={savedWalkPath(trip)}>Открыть сохранённую прогулку</Link>
    </div>
    {stops.length ? <ol className="saved-walk-stops" aria-label="Остановки прогулки">
      {stops.map((stop, index) => <li key={index}>
        <span className="saved-walk-number" aria-hidden="true">{index + 1}</span><span>{stop.name}</span>
      </li>)}
    </ol> : <p className="muted">В сохранённой прогулке нет остановок.</p>}
  </section>;
}

function routeLabel(trip: SavedTrip) {
  const flights = trip.option.outbound;
  if (flights?.length) return flights[0].from + ' → ' + flights[flights.length - 1].to;
  return trip.criteria.originCityId + ' → ' + trip.criteria.destinationCityId;
}

function TripList({ trips }: { trips: SavedTrip[] }) {
  if (!trips.length) return <div className="profile-card">
    <p>Сохранённых поездок пока нет. Подберите поездку и сохраните первый вариант.</p>
    <Link to="/">К планированию</Link>
  </div>;
  return <ul className="profile-collection" aria-label="Сохранённые поездки">
    {trips.map(trip => <li key={trip.id} className="profile-card">
      <h3><Link to={tripUrl(trip.id)}>{trip.option.title}</Link></h3>
      <p>{routeLabel(trip)}
        {' · '}{localDate(trip.criteria.outboundDate)} – {localDate(trip.criteria.returnDate)}</p>
      {trip.option.price.total && <p>{priceLabel(trip.option.price.total)}</p>}
    </li>)}
  </ul>;
}

function HistoryList({ conversations }: { conversations: ConversationSummary[] }) {
  if (!conversations.length) return <div className="profile-card">
    <p>История диалогов пока пуста.</p>
    <Link to="/">Начать планирование</Link>
  </div>;
  return <ol className="profile-collection" aria-label="Диалоги по последней активности">
    {conversations.map(conversation => <li key={conversation.id} className="profile-card">
      <h3><Link to={conversationUrl(conversation.id)}>{conversation.title}</Link></h3>
      <time dateTime={conversation.lastMessageAt ?? conversation.createdAt}>
        {changedAt(conversation.lastMessageAt ?? conversation.createdAt)}
      </time>
      {conversation.lastMessagePreview && <p>{conversation.lastMessagePreview}</p>}
    </li>)}
  </ol>;
}

function TripDetail({ trip }: { trip: SavedTrip }) {
  const navigate = useNavigate();
  const cancel = useRef<AbortController | null>(null);
  const [confirming, setConfirming] = useState(false);
  const [busy, setBusy] = useState(false);
  const [failed, setFailed] = useState(false);
  const { option, criteria } = trip;
  useEffect(() => () => cancel.current?.abort(), []);

  async function remove() {
    if (cancel.current) return;
    const request = new AbortController();
    cancel.current = request;
    setBusy(true);
    setFailed(false);
    try {
      await deleteTrip(trip.id, request.signal);
      if (!request.signal.aborted) navigate('/profile', { replace: true });
    } catch {
      if (!request.signal.aborted) setFailed(true);
    } finally {
      if (!request.signal.aborted) { cancel.current = null; setBusy(false); }
    }
  }

  return <article className="profile-card saved-trip-detail" aria-label="Сохранённая поездка">
    <header className="saved-trip-header">
      <h2>{option.title}</h2>
      <p className="saved-trip-route">{routeLabel(trip)}</p>
      <p className="saved-trip-summary">
        <time dateTime={criteria.outboundDate}>{localDate(criteria.outboundDate)}</time>
        {' – '}<time dateTime={criteria.returnDate}>{localDate(criteria.returnDate)}</time>
        <span>Взрослых: {criteria.adults}</span>
      </p>
    </header>
    <SavedTripPrice trip={trip} />
    <section className="saved-trip-flights" aria-label="Перелёты">
      <h3>Перелёты</h3>
      <p className="saved-flight-note">Даты и время местные для каждого аэропорта.</p>
      <div className="saved-flight-grid">
        <Flights title="Перелёт туда" segments={option.outbound} />
        <Flights title="Перелёт обратно" segments={option.inbound} />
      </div>
    </section>
    <section className="saved-trip-stay" aria-label="Жильё">
      <h3>Жильё</h3>
      {option.stay ? <div className="saved-stay-content">
        <div>
          <p className="saved-stay-kind">{option.stay.type === 'HOTEL' ? 'Отель' : 'Квартира'}</p>
          <h4>{option.stay.name}</h4>
          <p className="saved-stay-source">{option.stay.source}
            {option.stay.rating && <span className={option.stay.rating === 'Нет оценки' ? 'saved-stay-unrated' : 'saved-stay-rating'}>Рейтинг: {option.stay.rating}</span>}
          </p>
        </div>
        <div className="saved-stay-dates">
          <p><time dateTime={option.stay.checkIn}>{localDate(option.stay.checkIn)}</time>
            {' – '}<time dateTime={option.stay.checkOut}>{localDate(option.stay.checkOut)}</time></p>
          <p>Ночей: {option.stay.nights}</p>
        </div>
      </div> : <p className="muted">Данных о жилье нет.</p>}
    </section>
    <SavedWalk trip={trip} />
    <section className="saved-trip-controls" aria-label="Действия с поездкой">
      <h3>Действия</h3>
      {!confirming && <RefreshTripPrices trip={trip} />}
      <div className="profile-actions">
        <Link className="button secondary" to={conversationUrl(trip.conversationId, trip.id)}>Открыть разговор</Link>
        <Link className="button secondary" to={savedResultPath(trip)}>Открыть исходный подбор</Link>
        <Link className="button secondary" to={savedResultPath(trip) + '#search-chat'}>Продолжить диалог</Link>
        {!confirming && <button className="button secondary" onClick={() => setConfirming(true)}>Удалить поездку</button>}
      </div>
    </section>
    {confirming && <div className="profile-confirm" aria-label="Подтверждение удаления" role="group">
      <p>Удалится только поездка. Переписка останется в истории.</p>
      {failed && <p role="alert">Не удалось удалить поездку. Повторите попытку.</p>}
      <div className="profile-actions">
        <button className="button secondary" onClick={() => void remove()} disabled={busy}>
          {busy ? 'Удаляем…' : 'Удалить из сохранённых'}
        </button>
        <button className="button secondary" onClick={() => setConfirming(false)} disabled={busy}>Отмена</button>
      </div>
    </div>}
  </article>;
}

export function ProfileContent() {
  const [params] = useSearchParams();
  const trip = params.get('trip');
  const conversation = params.get('conversation');
  const fromTrip = params.get('fromTrip');
  const history = conversation !== null || (trip === null && params.get('tab') === 'history');
  return <section className="profile-content" aria-label="Личный кабинет">
    <nav className="profile-navigation" aria-label="Разделы профиля">
      <Link aria-current={!history ? 'page' : undefined} to="/profile">Мои поездки</Link>
      <Link aria-current={history ? 'page' : undefined} to="/profile?tab=history">История диалогов</Link>
    </nav>
    {conversation !== null ? <>
      {profileId(fromTrip) && <Link className="back" to={tripUrl(fromTrip)}>← К сохранённой поездке</Link>}
      {profileId(conversation) ? <Resource key={'conversation:' + conversation} load={s => getConversation(conversation, s)}>
        {data => <article className="profile-card" aria-label="Диалог" data-testid="profile-conversation" data-conversation-id={data.summary.id}>
          <h2>{data.summary.title}</h2>
          <Link className="button secondary" to={'/results' +
            (data.latestSearchId ? '/' + data.latestSearchId : '') + '?' +
            new URLSearchParams({ conversation: data.summary.id }) + '#search-chat'}>Продолжить диалог</Link>
          {!data.messages.length ? <p>В диалоге пока нет сообщений.</p> :
            <ol className="profile-messages" aria-label="Сообщения">
              {data.messages.map(message => <li key={message.id}>
                <strong>{message.role === 'USER' ? 'Вы' : 'Помощник'}</strong>
                <time dateTime={message.createdAt}>{changedAt(message.createdAt)}</time>
                <p>{answerText(message)}</p><AgentCards tools={message.tools}/>
              </li>)}
            </ol>}
          {data.searches.length > 0 && <section aria-label="Ранее показанные варианты">
            <h3>Ранее показанные варианты</h3>
            {[...data.searches].reverse().map(search => <div key={search.id}>
              <Link to={'/results/' + search.id + '?' + new URLSearchParams({ conversation: data.summary.id })}>
                Открыть подбор от {changedAt(search.createdAt)}
              </Link>
              {search.options.map(option => <div key={option.id}>
                <h4>{option.title}</h4><Price option={option} />
              </div>)}
            </div>)}
          </section>}
        </article>}
      </Resource> : <p role="alert">Диалог недоступен.</p>}
    </> : trip !== null ? <>
      <Link className="back" to="/profile">← К моим поездкам</Link>
      {profileId(trip) ? <Resource key={'trip:' + trip} load={s => getTrip(trip, s)}>
        {data => <TripDetail trip={data} />}
      </Resource> : <p role="alert">Поездка недоступна.</p>}
    </> : history ? <section aria-labelledby="history-title">
      <h2 id="history-title">История диалогов</h2>
      <Resource key="history" load={getHistory}>{data => <HistoryList conversations={data} />}</Resource>
    </section> : <section aria-labelledby="trips-title">
      <h2 id="trips-title">Мои поездки</h2>
      <Resource key="trips" load={getTrips}>{data => <TripList trips={data} />}</Resource>
    </section>}
  </section>;
}
