import { answerText, AgentCards, runTools } from '../planner/AgentTools';
import { useEffect, useId, useRef, useState } from 'react';
import type { FormEvent } from 'react';
import { ApiError } from '../../shared/api/http';
import { SearchConfirmation } from '../results/SearchConfirmation';
import { createConversation, postPlannerMessage } from './api';
import type { CityChoice, CriteriaDraft, PlannerRequest, PlannerResponse, SearchProposal, StayType } from './api';
import { TripSummary } from './TripSummary';
import { PendingRecommendationNotice, retryRecommendationText } from './PendingRecommendationNotice';
import { useCityCatalog } from './cityCatalog';
import './planner.css';

type StayScope = 'ANY' | StayType;
const stayOptions: ReadonlyArray<{ value: StayScope; label: string }> = [
  { value: 'ANY', label: 'Любое' },
  { value: 'HOTEL', label: 'Отель' },
  { value: 'APARTMENT', label: 'Квартира' },
];
const currencies = [
  { value: 'RUB', label: '₽ · RUB' },
  { value: 'USD', label: '$ · USD' },
  { value: 'EUR', label: '€ · EUR' },
  { value: 'TRY', label: '₺ · TRY' },
];
const dateError = 'Дата выезда должна быть позже даты заезда';
const isoDate = /^\d{4}-\d{2}-\d{2}$/;
function futureDate(days: number, months = 0) {
  const date = new Date();
  const day = date.getDate();
  date.setDate(1);
  date.setMonth(date.getMonth() + months);
  date.setDate(Math.min(day, new Date(date.getFullYear(), date.getMonth() + 1, 0).getDate()) + days);
  return [date.getFullYear(), date.getMonth() + 1, date.getDate()].map(n => String(n).padStart(2, '0')).join('-');
}

export interface PlannerProposalContext {
  conversationId: string;
  proposalMessageId: string;
  proposal: SearchProposal;
}

interface Props {
  onProposal?: (context: PlannerProposalContext) => void;
}

export function TripPlannerForm({ onProposal }: Props) {
  const uid = useId();
  const { label: cityLabel, observeReply } = useCityCatalog();
  const [text, setText] = useState('');
  const dialog = useRef<HTMLDialogElement>(null);
  const editor = useRef<HTMLTextAreaElement>(null);
  const log = useRef<HTMLDivElement>(null);
  const [history, setHistory] = useState<PlannerResponse[]>([]);
  const [origin, setOrigin] = useState('');
  const [destination, setDestination] = useState('');
  const [outbound, setOutbound] = useState('');
  const [returning, setReturning] = useState('');
  const [adults, setAdults] = useState('');
  const [amount, setAmount] = useState('');
  const [currency, setCurrency] = useState('RUB');
  const [stay, setStay] = useState<StayScope>('ANY');
  const [progress,setProgress] = useState('');
  const [sending, setSending] = useState(false);
  const [pendingText, setPendingText] = useState('');
  const [confirming, setConfirming] = useState(false);
  const [error, setError] = useState('');
  const reply = history.at(-1);
  const current: CriteriaDraft | undefined = reply?.criteriaDraft ?? reply?.proposal?.criteria;
  const busy = sending || confirming;
  const missing = new Set([...(reply?.missingFields ?? []), ...(reply?.conflictingFields ?? [])]);
  const [showFieldErrors, setShowFieldErrors] = useState(false);
  const conversation = useRef<string | undefined>(undefined);
  const pending = useRef<AbortController | undefined>(undefined);
  const retry = useRef<{ signature: string; key: string } | undefined>(undefined);

  const dateConflict = Boolean(outbound && returning && isoDate.test(outbound) && isoDate.test(returning) && returning <= outbound);
  const badMorphology = Boolean(outbound && !isoDate.test(outbound) || returning && !isoDate.test(returning));
  const badAdults = Boolean(adults && (!Number.isSafeInteger(Number(adults)) || Number(adults) < 1 || Number(adults) > 9));
  const badBudget = Boolean(amount && (!/^\d+(?:\.\d{1,2})?$/.test(amount) || !(Number(amount) > 0) || !Number.isSafeInteger(Math.round(Number(amount) * 100))));
  const requiresManualFields = !text.trim() && !(origin.trim() || destination.trim() || outbound || returning || adults || amount || stay !== 'ANY');

  useEffect(() => () => { pending.current?.abort(); }, []);

  useEffect(() => {
    if (log.current) log.current.scrollTop = log.current.scrollHeight;
    if (reply && !sending && !dialog.current?.open) {
      editor.current?.focus({ preventScroll: true });
      const latest = log.current?.lastElementChild;
      if (latest && latest.getBoundingClientRect().bottom > window.innerHeight) latest.scrollIntoView({ block: 'center' });
    }
  }, [reply, sending]);

  function openManual() {
    // Поля модального окна редактируют копию. Escape и отмена оставляют диалог без изменений.
    setOrigin(current?.originCityId ? cityLabel(current.originCityId, current.originText) : current?.originText ?? '');
    setDestination(current?.destinationCityId ? cityLabel(current.destinationCityId, current.destinationText) : current?.destinationText ?? '');
    setOutbound(current?.outboundDate ?? '');
    setReturning(current?.returnDate ?? '');
    setAdults(String(current?.adults ?? ''));
    setAmount(String(current?.budget?.amount ?? ''));
    setCurrency(current?.budget?.currency ?? 'RUB');
    setStay(current?.stayTypes?.length === 1 ? current.stayTypes[0] : 'ANY');
    setShowFieldErrors(false);
    setError('');
    dialog.current?.showModal();
  }

  function draft(): CriteriaDraft {
    return {
      ...(origin.trim() && { originText: origin.trim() }),
      ...(destination.trim() && { destinationText: destination.trim() }),
      ...(outbound && { outboundDate: outbound }),
      ...(returning && { returnDate: returning }),
      ...(adults && { adults: Number(adults) }),
      ...(amount && { budget: { amount: Number(amount), currency } }),
      stayTypes: stay === 'ANY' ? ['HOTEL', 'APARTMENT'] : [stay],
    };
  }

  async function send(tripText: string, form?: CriteriaDraft, cityChoice?: CityChoice) {
    if (pending.current || confirming || !tripText.trim()) return;
    const controller = new AbortController();
    pending.current = controller;
    setSending(true);
    setPendingText(tripText);
    setError('');
    const body: PlannerRequest = { text: tripText, ...(form && { form }), ...(cityChoice && { cityChoice }) };
    try {
      if (!conversation.current) {
        const created = await createConversation(controller.signal);
        if (controller.signal.aborted) return;
        conversation.current = created.id;
      }
      const conversationId = conversation.current;
      const signature = JSON.stringify([conversationId, body]);
      if (retry.current?.signature !== signature) retry.current = { signature, key: crypto.randomUUID() };
      const result = await postPlannerMessage(conversationId, body, retry.current.key, controller.signal);
      if (controller.signal.aborted) return;
      retry.current = undefined;
      observeReply(result);
      setHistory(entries => [...entries, result]);
      setPendingText('');
      if (tripText === text.trim()) setText('');
      dialog.current?.close();
      if (!form && !cityChoice) {
        const tools=await runTools(conversationId,result,controller.signal,setProgress);
        if (tools) setHistory(entries => entries.map(item => item===result ?
          {...item,assistantMessage:{...item.assistantMessage,tools}} : item));
      }
      if (controller.signal.aborted) return;
      if (result.action === 'PROPOSE_SEARCH' && result.proposal && !result.criteriaDraft?.pendingRecommendation) onProposal?.({
        conversationId,
        proposalMessageId: result.assistantMessage.id,
        proposal: result.proposal,
      });
    } catch (problem) {
      if (controller.signal.aborted) return;
      if (problem instanceof ApiError && problem.status === 400 && problem.problem) {
        setError(problem.problem.message);
      } else {
        setError('Не удалось отправить запрос. Попробуйте ещё раз.');
      }
    } finally {
      if (pending.current === controller) {
        pending.current = undefined;
        setSending(false);
      }
    }
  }

  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (dateConflict) return;
    setShowFieldErrors(true);
    if (badMorphology || badAdults || badBudget || requiresManualFields) return;
    const form = draft();
    // Контракт Messages требует непустой текст. В ручном режиме поля идут отдельно,
    // а реплика описывает действие без дублирования и без придумывания идентификаторов городов.
    void send(text.trim() || 'Подберите поездку по параметрам формы.', form);
  }

  function chooseCity(role: CityChoice['role'], choice: { id: string; name: string }) {
    if (reply) void send(choice.name, undefined, { role, cityId: choice.id, assistantMessageId: reply.assistantMessage.id });
  }

  function reset() {
    conversation.current = undefined;
    retry.current = undefined;
    setText('');
    setError('');
    setHistory([]);
    editor.current?.focus();
  }

  return <section className="planner-panel trip-planner" aria-label="Параметры поездки">
    {(reply || sending) && <section aria-label="Ответ планировщика">
      <div className="planner-log" ref={log} role="log" aria-label="Диалог с TripMind">
        {history.map(entry => <div key={entry.assistantMessage.id}>
          <p className="planner-user">{entry.userMessage.text}</p>
          <p className="planner-answer"><b>✦ TripMind</b><span>{answerText(entry.assistantMessage)}</span></p>
          <AgentCards tools={entry.assistantMessage.tools}/>
        </div>)}
        {sending && pendingText && <p className="planner-user">{pendingText}</p>}
      </div>
      {sending && <div className="agent-status" role="status">{progress || 'Обрабатываю сообщение'}
        <button type="button" onClick={()=>pending.current?.abort()}>Остановить</button></div>}
      {current && <TripSummary draft={current} />}
      {current?.pendingRecommendation && <PendingRecommendationNotice recommendation={current.pendingRecommendation}
        busy={busy} retry={() => { void send(retryRecommendationText); }} />}
      {reply?.cityChoices?.map(group => <div className="trip-planner__city-options" key={group.role}>
        <p>{group.role === 'ORIGIN' ? 'Выберите город вылета' : 'Выберите город назначения'}</p>
        {group.cities.map(choice => <button key={choice.id} className="button secondary" type="button"
          disabled={busy} onClick={() => chooseCity(group.role, choice)}>{choice.name} · {choice.countryCode}</button>)}
      </div>)}
      {missing.has('outboundDate') && <div className="planner-quick" role="group" aria-label="Дата вылета">
        <label>Выбрать дату<input type="date" min={futureDate(0)} disabled={busy} value=""
          onChange={e => { if (e.target.value && e.target.validity.valid) void send('Вылет ' + e.target.value, { outboundDate: e.target.value }); }} /></label>
        {[['Через неделю', futureDate(7)], ['Через месяц', futureDate(0, 1)]].map(([label, date]) =>
          <button type="button" key={label} disabled={busy} onClick={() => void send('Вылет ' + date, { outboundDate: date })}>{label}</button>)}
      </div>}
      {missing.has('adults') && <div className="planner-quick" role="group" aria-label="Число взрослых">
        {['Один', 'Двое', 'Трое'].map((label, i) =>
          <button key={label} type="button" disabled={busy} onClick={() => void send(label, { adults: i + 1 })}>{label}</button>)}
        <button type="button" disabled={busy} onClick={() => editor.current?.focus()}>Другое</button>
      </div>}
      {reply?.proposal && !current?.pendingRecommendation && !sending && conversation.current && <div className="planner-actions">
        <SearchConfirmation refresh={Boolean(reply.assistantMessage.tools?.search_flights)} key={reply.assistantMessage.id}
          context={{ conversationId: conversation.current, proposalMessageId: reply.assistantMessage.id, proposal: reply.proposal }}
          onBusyChange={setConfirming} />
        <button className="trip-planner__link-button" disabled={busy} onClick={openManual}>Изменить условия</button>
      </div>}
    </section>}
    <form className="planner-compose" onSubmit={e => { e.preventDefault(); void send(text.trim()); }}>
      <label htmlFor={uid + '-message'} className="trip-planner__sr-only">Описание поездки</label>
      <textarea ref={editor} aria-describedby={uid + '-privacy'} id={uid + '-message'} name="text" value={sending ? '' : text} maxLength={4000} rows={reply ? 2 : 3}
        disabled={busy} placeholder={reply ? 'Напишите ответ или измените условия…' : 'Например, из Москвы в Стамбул на неделю. Хочу отдохнуть на пляже…'}
        onChange={e => { setText(e.target.value); setError(''); }}
        onKeyDown={e => {
          if (e.key === 'Enter' && !e.shiftKey && !e.nativeEvent.isComposing) {
            e.preventDefault();
            void send(text.trim());
          }
        }} />
      <button type="submit" aria-label="Отправить" disabled={busy || !text.trim()}>↑</button>
    </form>
    <div className="planner-tools">
      <button type="button" className="trip-planner__link-button" disabled={busy} aria-haspopup="dialog" onClick={openManual}>
        Указать вручную
      </button>
      {reply && <button className="trip-planner__link-button" disabled={busy} onClick={reset}>Новый диалог</button>}
    </div>
    <p className="planner-privacy" id={uid + '-privacy'}>В режиме ИИ сообщения о поездке передаются GigaChat. Не указывайте личные данные.</p>
    {sending && <p role="status">Уточняю условия поездки…</p>}
    {error && !dialog.current?.open && <p className="trip-planner__error" role="alert">{error}</p>}
    <dialog className="planner-modal" ref={dialog} aria-labelledby={uid + '-title'}
      onCancel={e => { if (sending) e.preventDefault(); }} onClose={() => setError('')}>
      <div className="planner-tools">
        <h2 id={uid + '-title'}>Параметры поездки</h2>
        <button type="button" disabled={busy} aria-label="Закрыть" onClick={() => dialog.current?.close()}>×</button>
      </div>
      <form noValidate onSubmit={submit}>
      <fieldset className="trip-planner__fields" disabled={busy}>
        <legend className="trip-planner__sr-only">Данные поездки</legend>
        <div className="trip-planner__cities" id={uid + '-cities'}>
          <label>Город вылета
            <input name="originText" type="text" value={origin} maxLength={120} placeholder="Москва"
              onChange={event => { setOrigin(event.currentTarget.value); }} />
          </label>
          <label>Город назначения
            <input name="destinationText" type="text" value={destination} maxLength={120} placeholder="Стамбул"
              onChange={event => { setDestination(event.currentTarget.value); }} />
          </label>
        </div>
        <div className={'trip-planner__dates' + (dateConflict ? ' trip-planner__dates--invalid' : '')}>
          <label>Заезд
            <input name="outboundDate" type="date" value={outbound}
              onChange={event => { setOutbound(event.currentTarget.value); }} />
          </label>
          {dateConflict && <div className="trip-planner__date-error" id={uid + '-date-error'} role="alert">
            <span aria-hidden="true">⚠</span><span>{dateError}</span>
          </div>}
          <label>Выезд
            <input name="returnDate" type="date" value={returning}
              aria-invalid={dateConflict || undefined}
              aria-describedby={dateConflict ? uid + '-date-error' : undefined}
              onChange={event => { setReturning(event.currentTarget.value); }} />
          </label>
        </div>
        <div className="trip-planner__numbers">
          <label>Взрослые
            <input name="adults" type="number" inputMode="numeric" min={1} step={1} value={adults}
              aria-invalid={badAdults || undefined} aria-describedby={badAdults ? uid + '-adults-error' : undefined}
              onChange={event => { setAdults(event.currentTarget.value); }} />
            {badAdults && <span className="trip-planner__hint-error" id={uid + '-adults-error'}>Укажите от 1 до 9 взрослых.</span>}
          </label>
          <label>Общий бюджет
            <input name="budget" type="number" inputMode="decimal" min={0.01} step={0.01} value={amount} placeholder="120 000"
              aria-invalid={badBudget || undefined} aria-describedby={badBudget ? uid + '-budget-error' : undefined}
              onChange={event => { setAmount(event.currentTarget.value); }} />
            {badBudget && <span className="trip-planner__hint-error" id={uid + '-budget-error'}>Укажите положительную сумму, не более двух знаков после запятой.</span>}
          </label>
          <label>Валюта
            <select name="currency" value={currency} onChange={event => { setCurrency(event.currentTarget.value); }}>
              {!currencies.some(item => item.value === currency) && <option>{currency}</option>}
              {currencies.map(item => <option key={item.value} value={item.value}>{item.label}</option>)}
            </select>
          </label>
        </div>
        <fieldset className="trip-planner__stay">
          <legend className="trip-planner__sr-only">Тип жилья</legend>
          {stayOptions.map(option => <label key={option.value} className="trip-planner__stay-choice">
            <input className="trip-planner__sr-only" type="radio" name="stayType" value={option.value}
              checked={stay === option.value} onChange={() => { setStay(option.value); }} />
            <span>{option.label}</span>
          </label>)}
        </fieldset>
        {showFieldErrors && requiresManualFields && <p className="trip-planner__hint-error" role="alert">
          Укажите хотя бы один параметр поездки.
        </p>}
        {showFieldErrors && badMorphology && <p className="trip-planner__hint-error" role="alert">Укажите календарные даты с четырёхзначным годом.</p>}
        {error && <p className="trip-planner__error" role="alert">{error}</p>}
        <div className="planner-actions">
          <button className="button secondary" type="button" onClick={() => dialog.current?.close()}>Отмена</button>
          <button className="button primary" type="submit" disabled={dateConflict || busy}>
            {sending ? 'Сохраняем…' : 'Сохранить'}
          </button>
        </div>
      </fieldset>
      </form>
    </dialog>
  </section>;
}
