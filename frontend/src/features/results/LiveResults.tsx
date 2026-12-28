import { useEffect, useState } from 'react';
import { Link, useLocation } from 'react-router';
import { useBookmarks } from '../bookmarks/useBookmarks';
import { useSession } from '../auth/session';
import { currentPreviousSearch, keepPreviousSearch } from './previousSearch';
import { useDialogue } from './useDialogue';
import { useResultReference } from './useResultReference';
import type { FlightSegment, SearchOption, SearchResult, SearchState } from './api';
import { localDate, priceLabel, verificationTime } from './format';
import { useCityCatalog } from '../planner/cityCatalog';
import { restartSearch } from './api';
import { SearchActionButton } from './SearchActionButton';
import { useSearchStatus } from './useSearchStatus';
import { SearchClarification } from './SearchClarification';
import './results.css';

const statusText: Record<SearchState, string> = {
  PENDING: 'Подбор в очереди',
  RUNNING: 'Подбираем перелёт и жильё',
  COMPLETED: 'Подбор завершён',
  PARTIAL: 'Подбор завершён с неполными данными',
  FAILED: 'Не удалось завершить подбор',
};
const sourceNames: Record<string, string> = {
  FLIGHTS: 'Перелёты', HOTELS: 'Отели', APARTMENTS: 'Квартиры', EXCHANGE: 'Курс валют',
  SEARCH: 'Поиск', PLACES: 'Места', ROUTING: 'Маршрут', WEATHER: 'Погода',
};
const optionHash = /^#search-option-([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})$/i;

const rankingReasons = {
  cheapest: 'Самая низкая подтверждённая цена среди подходящих вариантов.',
  convenient: 'Удобнее вернуться: сравнили местное время прилёта, пересадки и длительность.',
  otherStay: 'Другой допустимый тип жилья.',
} as const;
type RankAccent = 'cheapest' | 'convenient' | 'otherStay';

const rankLabels: Record<RankAccent, string> = {
  cheapest: 'Лучшая цена', convenient: 'Удобное возвращение', otherStay: 'Другой тип жилья',
};

function confirmedTotal(option: SearchOption, currency: string) {
  const { price } = option;
  return price.status === 'COMPLETE' && price.total?.currency === currency
    && Number.isFinite(price.total.amount) && price.total.amount > 0 ? price.total : undefined;
}

function rankingAccents(options: SearchOption[], currency: string) {
  const comparable = options.filter(option => confirmedTotal(option, currency));
  const least = Math.min(...comparable.map(option => confirmedTotal(option, currency)!.amount));
  const lowest = comparable.filter(option => confirmedTotal(option, currency)!.amount === least);
  // Prefer the explicit reason emitted by OptionRanker. In the deterministic fixture
  // "Минимум затрат" is the backend's original label, not a guess based on card position.
  const cheapest = lowest.find(option => option.reason === rankingReasons.cheapest)
    ?? (comparable.length > 1 ? lowest.find(option => option.title === 'Минимум затрат' && !option.reason) : undefined);
  const accents = new Map<string, RankAccent>();
  if (cheapest) accents.set(cheapest.id, 'cheapest');
  for (const option of comparable) {
    if (option.id === cheapest?.id) continue;
    if (option.reason === rankingReasons.convenient) accents.set(option.id, 'convenient');
    else if (option.reason === rankingReasons.otherStay) accents.set(option.id, 'otherStay');
  }
  return accents;
}

function LocalSegment({ flight }: { flight: FlightSegment }) {
  const departureDate = flight.departure.slice(0, 10);
  const arrivalDate = flight.arrival.slice(0, 10);
  const nextDay = Date.parse(arrivalDate) - Date.parse(departureDate) === 86_400_000;
  return <li className="result-segment">
    <p className="result-segment-route"><strong>{flight.number} · {flight.from} → {flight.to}</strong></p>
    <p className="result-segment-time">Вылет: <time dateTime={flight.departure}>{localDate(departureDate)}, <strong className="result-clock">{flight.departure.slice(11, 16)}</strong></time></p>
    <p className="result-segment-time">Прилёт: <time dateTime={flight.arrival}>{localDate(arrivalDate)}, <strong className="result-clock">{flight.arrival.slice(11, 16)}</strong></time></p>
    {nextDay && <p className="result-next-day">Прилёт на следующий день</p>}
  </li>;
}

type BookmarkControl = { saved: boolean; disabled: boolean; saving: boolean; save: () => void };

function TripOption({ option, searchId, budgetCurrency, bookmark, selected, historical, preview, chatSelected, chatBusy, choose, accent }: {
  option: SearchOption; searchId: string; budgetCurrency: string; bookmark?: BookmarkControl; selected?: boolean; historical?: boolean;
  preview?: boolean; chatSelected?: boolean; chatBusy?: boolean; choose?: () => void; accent?: RankAccent;
}) {
  const { price, stay, outbound, inbound } = option;
  const fare = price.roundTrip ?? price.originalRoundTrip;
  const stayAmount = price.stay ?? price.originalStay;
  const sources = [...new Set([...(option.sources ?? []), ...(stay ? [stay.source] : [])])];
  const amount = (value: typeof fare) => value
    ? priceLabel(value) + (value.currency !== budgetCurrency ? ' (исходная валюта)' : '')
    : 'Нет полной цены';
  const total = confirmedTotal(option, budgetCurrency);
  return <article className={'option-card result-option' + (selected ? ' bookmark-selected' : '') + (chatSelected ? ' chat-option-selected' : '')}
    id={(preview ? 'previous-option-' : 'search-option-') + option.id} tabIndex={-1}
    data-testid={preview ? 'previous-search-option' : 'search-option'} data-bookmark-selected={selected || undefined}
    data-chat-selected={chatSelected || undefined}>
    {accent && <p className={'result-rank-badge result-rank-' + accent}>{rankLabels[accent]}</p>}
    <h2>{option.title}</h2>
    <p className={'option-price' + (!total ? ' result-price-unconfirmed' : '')}>{total ? priceLabel(total) : 'Итог не подтверждён'}</p>
    <dl className="result-breakdown">
      <div><dt>Перелёт за группу</dt><dd>{amount(fare)}</dd></div>
      <div><dt>Жильё за весь период</dt><dd>{amount(stayAmount)}</dd></div>
    </dl>
    <div className="option-detail">
      <section className="result-flights" aria-label="Рейсы">
        <p className="result-local-note">Даты и время местные для каждого аэропорта.</p>
        {([['Туда', outbound], ['Обратно', inbound]] as const).map(([label, segments]) => <div className="result-leg" key={label}>
          <p className="result-leg-label">{label}</p>
          {segments?.length
            ? <ul>{segments.map((flight, index) => <LocalSegment key={flight.number + flight.departure + index} flight={flight} />)}</ul>
            : <p>Данных о рейсе нет.</p>}
        </div>)}
      </section>
      {stay && <section className="result-stay" aria-label="Жильё">
        <p className="result-stay-kind">{stay.type === 'HOTEL' ? 'Отель' : 'Квартира'}</p>
        <p className="result-stay-name"><strong>{stay.name}</strong></p>
        <p className="result-stay-dates">{localDate(stay.checkIn)} → {localDate(stay.checkOut)}. Ночей: {stay.nights}.</p>
        {stay.rating && <p className={stay.rating === 'Нет оценки' ? 'result-rating-unavailable' : 'result-rating'}>Рейтинг: {stay.rating}</p>}
      </section>}
      {sources.length > 0 && <p className="result-sources">Источники: {sources.join(', ')}.</p>}
      {option.reason && <p className="result-reason">{option.reason}</p>}
      <p className="result-checked">Цена проверена: <time dateTime={option.checkedAt}>{verificationTime(option.checkedAt)}</time>.</p>
    </div>
    <div className="bookmark-actions result-actions">
      {!historical && <Link className="button secondary result-walk-action" to={'/walk/' + encodeURIComponent(searchId) + '/' + encodeURIComponent(option.id)}>
        Открыть прогулку
      </Link>}
      {!historical && bookmark && <button type="button" className="button secondary result-save-action" aria-pressed={bookmark.saved}
        aria-label={bookmark.saved ? 'Сохранено: ' + option.title : 'Сохранить: ' + option.title}
        disabled={bookmark.disabled} onClick={bookmark.save}>
        {bookmark.saving ? 'Сохраняем…' : bookmark.saved ? 'В закладках' : 'Сохранить'}
      </button>}
      {choose && <button className="button secondary result-choose-action" type="button" aria-pressed={Boolean(chatSelected)}
        aria-label={'Выбрать для уточнения: ' + option.title} disabled={chatBusy} onClick={choose}>
        {chatSelected ? 'Выбран для уточнения' : 'Выбрать для уточнения'}
      </button>}
      {historical && selected && <p className="result-saved-label">Сохранённый вариант</p>}
    </div>
  </article>;
}

function SearchContent({ data, bookmark, selectedOptionId, historical, onSelect, chatBusy, chatOptionId }: {
  data: SearchResult; bookmark?: (optionId: string) => BookmarkControl | undefined;
  selectedOptionId?: string; historical?: boolean;
  onSelect?: (id: string) => void; chatBusy?: boolean; chatOptionId?: string;
}) {
  const { label: cityLabel, ensureKnown } = useCityCatalog();
  const { criteria, status } = data;
  useEffect(() => { ensureKnown(criteria.originCityId, criteria.destinationCityId); }, [ensureKnown, criteria.originCityId, criteria.destinationCityId]);
  const origin = cityLabel(criteria.originCityId);
  const destination = cityLabel(criteria.destinationCityId);
  const accents = rankingAccents(data.options, criteria.budget.currency);
  return <>
    <p className="subtitle">{origin} → {destination} · взрослых: {criteria.adults} · бюджет {priceLabel(criteria.budget)}</p>
    <p className="result-state" role="status">{statusText[status]}</p>
    {(status === 'PENDING' || status === 'RUNNING') && !historical && <p className="muted">
      Запросы к сервисам могут занимать до минуты каждый. Результаты появятся автоматически; обновлять страницу или запускать подбор повторно не нужно.
    </p>}
    {data.sourceTripId && <div className="notice result-refresh">
      <p>Это новый подбор по условиям закладки. Сохранённая цена не изменена.</p>
      <Link to={'/profile?' + new URLSearchParams({ trip: data.sourceTripId })}>К исходной закладке</Link>
    </div>}
    {data.warnings.length > 0 && <ul className="result-warnings" aria-label="Предупреждения">
      {data.warnings.map((warning, index) => <li key={warning.code + warning.source + index}>
        <strong>{sourceNames[warning.source] ?? warning.source}: </strong><span>{warning.message}</span>
      </li>)}
    </ul>}
    {(status === 'COMPLETED' || status === 'PARTIAL') && (
      data.options.length > 0
        ? <section className="cards result-cards" aria-label="Найденные варианты">
            {data.options.slice(0, 3).map(option => <TripOption key={option.id} option={option} searchId={data.id}
              budgetCurrency={criteria.budget.currency} accent={accents.get(option.id)} bookmark={bookmark?.(option.id)} selected={option.id === selectedOptionId}
              historical={historical} chatBusy={chatBusy} chatSelected={chatOptionId === option.id}
              choose={onSelect && (() => onSelect(option.id))} />)}
          </section>
        : <div className="notice result-empty">
            <p>{status === 'PARTIAL' ? 'По доступным данным вариантов пока нет.' : 'Подходящих вариантов нет.'}</p>
            {data.nearestTotal && <p>Ближайшая сумма: <strong>{priceLabel(data.nearestTotal)}</strong>.</p>}
            <p>Уточните условия поездки, чтобы попробовать другой вариант.</p>
          </div>
    )}
    {status === 'FAILED' && !historical && <div className="notice result-empty">
      <p>Этот подбор не завершился. Повторите его или измените условия ниже.</p>
      <SearchActionButton
        label="Повторить подбор" retryLabel="Повторить запуск подбора"
        previousSearchId={data.id} execute={(key, signal) => restartSearch(data, key, signal)}
      />
    </div>}
    {data.options.length > 0 && <p className="note">Суммы за группу. Питание, трансферы и входные билеты не включены.</p>}
  </>;
}

export function LiveResults({ searchId }: { searchId: string }) {
  const { data, error, missing, reconnecting, retry } = useSearchStatus(searchId);
  const { pathname, search, state, hash } = useLocation();
  const { session } = useSession();
  const [draft, setDraft] = useState('');
  const [chatOption, setChatOption] = useState<string>();
  const [chatBusy, setChatBusy] = useState(false);
  const bookmarks = useBookmarks(searchId);
  const reference = useResultReference(searchId, bookmarks.ownerId);
  const previous = typeof state?.previousSearchId === 'string' ? state.previousSearchId : undefined;
  const priorOnEmpty = state?.previousOnEmpty === true;
  const issue = typeof state?.bookmarkIssue === 'string' ? state.bookmarkIssue : undefined;
  const linkedTrip = reference.value?.kind === 'trip' ? reference.value.trip : undefined;
  const previousSnapshot = reference.value?.kind === 'conversation' ? reference.value.snapshot : undefined;
  const conversationId = data?.conversationId ?? (missing ? linkedTrip?.conversationId ?? previousSnapshot?.conversationId : undefined);
  const dialogue = useDialogue(conversationId);
  const viewer = session.status === 'member' ? 'account:' + session.profile.id
    : session.status === 'guest' ? 'guest' : undefined;
  const carry = currentPreviousSearch(searchId, viewer);
  const historyPrior = previous ? dialogue.data?.searches.find(item => item.id === previous) : undefined;
  const prior = [carry, historyPrior].find(item => item && item.id !== searchId &&
    (!data || item.conversationId === data.conversationId) && item.options.length);
  const waiting = !data || data.status === 'PENDING' || data.status === 'RUNNING';
  const showPrevious = Boolean(prior && !error && (waiting || priorOnEmpty && !data?.options.length));
  const selected = linkedTrip && linkedTrip.conversationId === data?.conversationId ? linkedTrip.sourceOptionId : undefined;
  const historySelection = dialogue.data?.selectedOption?.searchId === searchId ? dialogue.data.selectedOption.optionId : undefined;
  // Удалённый поиск можно выбрать из снимка переписки, не только из закладки.
  const savedHistorySnapshot = missing && linkedTrip ? dialogue.data?.searches.find(item => item.id === searchId) : undefined;
  const chatOptions = data?.options ?? previousSnapshot?.options ?? (linkedTrip && savedHistorySnapshot
    ? savedHistorySnapshot.options.filter(option => option.id === linkedTrip.sourceOptionId) : []);
  const selectedForChat = chatOptions.find(option =>
    option.id === (chatOption ?? selected ?? (missing ? linkedTrip?.sourceOptionId : undefined) ?? historySelection));
  const selection = selectedForChat ? { searchId, optionId: selectedForChat.id } : undefined;

  const cardIdFromWalk = optionHash.exec(hash)?.[1].toLowerCase();
  const visibleOptions = data ? data.options.slice(0, 3) : missing && linkedTrip
    ? [linkedTrip.option] : missing && previousSnapshot ? previousSnapshot.options.slice(0, 3) : [];
  const requestedCard = hash === '#search-chat' ? undefined : cardIdFromWalk ?? selected ?? (missing ? linkedTrip?.option.id : undefined);
  const focusCard = requestedCard && visibleOptions.some(option => option.id === requestedCard) ? requestedCard : undefined;

  useEffect(() => {
    if (!focusCard) return;
    const frame = requestAnimationFrame(() => {
      const target = document.getElementById('search-option-' + focusCard);
      target?.focus({ preventScroll: true });
      target?.scrollIntoView({ block: 'center' });
    });
    return () => cancelAnimationFrame(frame);
  }, [focusCard]);

  if (reference.private) {
    return <div className="notice result-empty">
      <p>Войдите, чтобы открыть сохранённый подбор.</p>
      <Link className="button secondary" to="/login" state={{ returnTo: pathname + search + hash }}>Войти</Link>
    </div>;
  }

  const bookmarkBar = bookmarks.member && <div className="bookmark-toolbar">
    <Link to="/profile">Мои поездки</Link>
    {bookmarks.trips && <span role="status">Сохранено: {bookmarks.trips.length}</span>}
    {bookmarks.listFailed && <button className="button secondary" onClick={bookmarks.reload}>Повторить загрузку закладок</button>}
  </div>;

  function remember(acceptedId: string) {
    const source = data ?? previousSnapshot;
    if (source && viewer) keepPreviousSearch(acceptedId, source, viewer);
  }

  function chat(id: string, criteria: SearchResult['criteria']) {
    return <SearchClarification key={id + ':' + searchId}
      conversationId={id} searchId={searchId} criteria={criteria} dialogue={dialogue}
      selected={selection} selectedTitle={selectedForChat?.title} onDraftChange={setDraft}
      onBusyChange={setChatBusy} onSearchAccepted={remember} />;
  }

  if (missing && linkedTrip) {
    return <>
      {bookmarkBar}
      <div className="notice result-empty" role="status">
        <p>Исходная выдача больше недоступна. Ниже сохранённый снимок выбранного варианта, цены не обновлялись.</p>
        <Link to={'/profile?' + new URLSearchParams({ trip: linkedTrip.id })}>К сохранённой поездке</Link>
      </div>
      <section className="cards result-cards bookmark-fallback" aria-label="Сохранённый снимок">
        <TripOption option={linkedTrip.option} searchId={searchId} budgetCurrency={linkedTrip.criteria.budget.currency} selected historical />
      </section>
      {chat(linkedTrip.conversationId, linkedTrip.criteria)}
    </>;
  }

  if (missing && previousSnapshot) {
    return <>
      {bookmarkBar}
      <div className="notice result-empty" role="status">
        <p>Исходная выдача больше недоступна. Ниже снимок, сохранённый в переписке; цены не обновлялись.</p>
        <Link to={'/profile?' + new URLSearchParams({ conversation: previousSnapshot.conversationId })}>К переписке</Link>
      </div>
      <SearchContent data={previousSnapshot} historical onSelect={setChatOption} chatBusy={chatBusy}
        chatOptionId={selectedForChat?.id} />
      {chat(previousSnapshot.conversationId, previousSnapshot.criteria)}
    </>;
  }

  function forOption(optionId: string): BookmarkControl | undefined {
    if (!data) return;
    const saved = bookmarks.trips?.some(trip => trip.sourceSearchId === searchId && trip.sourceOptionId === optionId)
      || optionId === selected;
    return {
      saved: Boolean(saved),
      disabled: !bookmarks.canChoose || Boolean(bookmarks.busy) || Boolean(saved),
      saving: bookmarks.busy === optionId,
      save: () => { void bookmarks.choose({ conversationId: data.conversationId, searchId, optionId }, draft); },
    };
  }

  return <>
    {previous && previous !== searchId && /^[0-9a-f-]{36}$/i.test(previous) &&
      <Link className="result-previous" to={'/results/' + previous}>Предыдущий подбор</Link>}
    {bookmarkBar}
    {(issue || bookmarks.error) && <p className="search-error" role="alert">{issue ?? bookmarks.error}</p>}
    {reference.error && <p className="search-error" role="alert">Связанный снимок или диалог недоступен.</p>}
    {(!data && !error && !reconnecting || missing && reference.loading) && <p role="status" className="muted">Загружаем состояние подбора…</p>}
    {reconnecting && <p role="status" className="muted">Временно не удалось получить состояние. Повторяем проверку автоматически, не запуская новый подбор.</p>}
    {data && <SearchContent data={data} bookmark={forOption} selectedOptionId={selected}
      onSelect={setChatOption} chatBusy={chatBusy} chatOptionId={selectedForChat?.id} />}
    {showPrevious && prior && <section className="previous-search" aria-label="Предыдущие результаты">
      <h2>Предыдущие результаты</h2>
      <p>{waiting ? 'Новый подбор ещё выполняется. Ниже предыдущая выдача.'
        : 'Исходные варианты остаются доступны.'}</p>
      <div className="cards result-cards">{prior.options.slice(0, 3).map(option => <TripOption key={option.id}
        option={option} searchId={prior.id} budgetCurrency={prior.criteria.budget.currency} historical preview />)}</div>
    </section>}
    {error && !(missing && reference.loading) && <div className="notice result-empty">
      <p role="alert">{error}</p>
      <button className="button secondary" type="button" onClick={retry}>Повторить проверку</button>
    </div>}
    {data && !error && chat(data.conversationId, data.criteria)}
  </>;
}
