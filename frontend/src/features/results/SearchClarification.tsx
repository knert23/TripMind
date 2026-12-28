import { answerText, AgentCards, runTools } from '../planner/AgentTools';
import { useEffect, useRef, useState } from 'react';
import { useLocation } from 'react-router';
import { ApiError } from '../../shared/api/http';
import { postPlannerMessage } from '../planner/api';
import type { CityRole, CriteriaDraft, OptionReference, PlannerRequest, PlannerResponse, TripCriteria } from '../planner/api';
import { SearchConfirmation } from './SearchConfirmation';
import { localDate, priceLabel, verificationTime } from './format';
import { useCityCatalog } from '../planner/cityCatalog';
import { TripSummary } from '../planner/TripSummary';
import { PendingRecommendationNotice, retryRecommendationText } from '../planner/PendingRecommendationNotice';
import { clearBookmarkDraft, readBookmarkDraft } from '../bookmarks/draft';
import { SearchActionButton } from './SearchActionButton';
import { prepareManualSearch } from './api';
import { ManualDialogueForm } from './ManualDialogueForm';
import type { Dialogue } from './useDialogue';

const fieldLabels: Record<string, string> = {
  originCityId: 'город вылета', destinationCityId: 'город назначения',
  outboundDate: 'дата вылета', returnDate: 'дата возвращения', adults: 'число взрослых', budget: 'бюджет',
};
const windows = { MORNING: 'утром', AFTERNOON: 'днём', EVENING: 'вечером', NIGHT: 'ночью' };

export function SearchClarification({
  conversationId, searchId, criteria, dialogue, selected, selectedTitle, onDraftChange, onBusyChange, onSearchAccepted,
}: {
  conversationId: string; searchId?: string; criteria?: TripCriteria; dialogue: Dialogue;
  selected?: OptionReference; selectedTitle?: string;
  onDraftChange?: (text: string) => void;
  onBusyChange?: (busy: boolean) => void;
  onSearchAccepted?: (id: string) => void;
}) {
  const { label: cityLabel, ensureKnown, observeReply } = useCityCatalog();
  const { hash } = useLocation();
  const section = useRef<HTMLElement | null>(null);
  const [text, setText] = useState(() => searchId ? readBookmarkDraft(searchId, conversationId) : '');
  const [reply, setReply] = useState<PlannerResponse>();
  const [latestDraft, setLatestDraft] = useState<CriteriaDraft | null>();
  const activeDraft = latestDraft === undefined ? dialogue.data?.criteriaDraft : latestDraft ?? undefined;
  const recommendation = activeDraft?.pendingRecommendation;
  const [manual, setManual] = useState<{ criteria: TripCriteria; key: number }>();
  const manualRevision = useRef(0);
  const [error, setError] = useState('');
  const [progress,setProgress] = useState('');
  const [sending, setSending] = useState(false);
  const [confirming, setConfirming] = useState(false);
  const pending = useRef<AbortController | undefined>(undefined);
  const lastAttempt = useRef<{ signature: string; key: string } | undefined>(undefined);
  const lastForm = useRef<CriteriaDraft | undefined>(undefined);
  const base = reply?.proposal?.replan?.baseOption;
  const matchesReplan = !base || selected?.searchId === base.searchId && selected?.optionId === base.optionId;

  useEffect(() => () => { pending.current?.abort(); }, []);
  useEffect(() => { ensureKnown(criteria?.originCityId, criteria?.destinationCityId); }, [ensureKnown, criteria?.originCityId, criteria?.destinationCityId]);
  useEffect(() => { onDraftChange?.(text); }, [onDraftChange, text]);
  useEffect(() => { onBusyChange?.(sending || confirming); }, [onBusyChange, sending, confirming]);
  useEffect(() => {
    if (hash !== '#search-chat') return;
    const frame = requestAnimationFrame(() => {
      section.current?.focus({ preventScroll: true });
      section.current?.scrollIntoView({ block: 'start' });
    });
    return () => cancelAnimationFrame(frame);
  }, [hash]);

  async function send(body: PlannerRequest, clearDraft = false) {
    if (!body.text.trim() || pending.current || confirming) return;
    const submitted = selected ? { ...body, selectedOption: selected } : body;
    const controller = new AbortController();
    pending.current = controller;
    const signature = JSON.stringify(submitted);
    if (lastAttempt.current?.signature !== signature) lastAttempt.current = { signature, key: crypto.randomUUID() };
    setSending(true);
    setError('');
    setManual(undefined);
    try {
      const result = await postPlannerMessage(conversationId, submitted, lastAttempt.current.key, controller.signal);
      if (controller.signal.aborted) return;
      lastAttempt.current = undefined;
      lastForm.current = body.form;
      observeReply(result);
      dialogue.append(result.userMessage, result.assistantMessage);
      setReply(result);
      if (!body.form && !body.cityChoice) {
        const tools=await runTools(conversationId,result,controller.signal,setProgress);
        if (tools) {
          const assistantMessage={...result.assistantMessage,tools};
          dialogue.append(assistantMessage);
          setReply({...result,assistantMessage});
        }
      }
      setLatestDraft(result.criteriaDraft ?? result.proposal?.criteria ?? null);
      if (clearDraft) {
        setText('');
        if (searchId) clearBookmarkDraft(searchId, conversationId);
      }
    } catch (problem) {
      if (controller.signal.aborted) return;
      setError(problem instanceof ApiError && problem.status === 400 && problem.problem
        ? problem.problem.message : 'Не удалось отправить уточнение. Попробуйте ещё раз.');
    } finally {
      if (pending.current === controller) {
        pending.current = undefined;
        setSending(false);
      }
    }
  }

  function chooseCity(role: CityRole, city: {id: string; name: string}) {
    if (!reply) return;
    const form = lastForm.current ? { ...lastForm.current } : undefined;
    if (form && role === 'ORIGIN') { delete form.originCityId; form.originText = city.name; }
    if (form && role === 'DESTINATION') { delete form.destinationCityId; form.destinationText = city.name; }
    void send({
      text: city.name,
      ...(form && { form }),
      cityChoice: { role, cityId: city.id, assistantMessageId: reply.assistantMessage.id },
    });
  }

  return <section className="notice search-clarification" ref={section} id="search-chat" tabIndex={-1}
    aria-label="Уточнить поездку">
    <h2>Уточнить поездку</h2>
    {selectedTitle && <p className="chat-selection">Выбран вариант: <strong>{selectedTitle}</strong>.</p>}
    {dialogue.loading && <p role="status">Загружаем переписку…</p>}
    {dialogue.error && <div className="chat-history-error">
      <p>Не удалось загрузить предыдущие реплики.</p>
      <button className="button secondary" type="button" onClick={dialogue.retry}>Повторить загрузку переписки</button>
    </div>}
    {dialogue.history.length > 0 && <ol className="search-dialogue" aria-label="Переписка в этом диалоге">
      {dialogue.history.map(message => <li key={message.id} className={'search-dialogue__' + message.role.toLowerCase()}
        data-testid="dialogue-message">
        <div><strong>{message.role === 'USER' ? 'Вы' : 'Помощник'}</strong>
          {' · '}<time dateTime={message.createdAt}>{verificationTime(message.createdAt)}</time></div>
        <p role={message.id === reply?.assistantMessage.id ? 'status' : undefined}>{answerText(message)}</p>
        <AgentCards tools={message.tools}/>
      </li>)}
    </ol>}
    {activeDraft && <TripSummary draft={activeDraft} />}
    {recommendation && <PendingRecommendationNotice recommendation={recommendation} busy={sending || confirming}
      retry={() => { void send({ text: retryRecommendationText }); }} />}
    <form onSubmit={event => { event.preventDefault(); void send({ text: text.trim() }, true); }}>
      <label>
        <span>Ваше уточнение</span>
        <textarea name="searchFollowup" value={text} maxLength={4000} rows={2}
          placeholder="Например: а если на день позже?" disabled={sending || confirming}
          onChange={event => {
            if (searchId) clearBookmarkDraft(searchId, conversationId);
            setText(event.currentTarget.value); setError(''); setReply(undefined); setManual(undefined);
          }} />
      </label>
      {sending && <div className="agent-status" role="status">{progress || 'Обрабатываю сообщение'}
        <button type="button" onClick={()=>pending.current?.abort()}>Остановить</button></div>}
      <button className="button secondary" type="submit" disabled={!text.trim() || sending || confirming}>
        {sending ? 'Отправляем…' : 'Отправить уточнение'}
      </button>
    </form>
    {error && <p className="search-error" role="alert">{error}</p>}
    {reply?.action === 'MANUAL_MODE' && <ManualDialogueForm key={reply.assistantMessage.id} criteria={criteria} draft={reply.criteriaDraft} disabled={sending || confirming}
      resolve={form => { void send({ text: 'Уточните города по параметрам формы.', form }); }}
      prepare={value => {
        if (recommendation) void send({ text: 'Уточните города по параметрам формы.', form: value });
        else setManual({ criteria: value, key: ++manualRevision.current });
      }} changed={() => setManual(undefined)} />}
    {manual && !recommendation && <div className="search-clarification__reply">
      <p>Ручной подбор: {cityLabel(manual.criteria.originCityId)} → {cityLabel(manual.criteria.destinationCityId)}.
        Бюджет: {priceLabel(manual.criteria.budget)}.</p>
      <SearchActionButton key={manual.key} label="Запустить ручной подбор" retryLabel="Повторить запуск подбора"
        previousSearchId={searchId} execute={(key, signal) => prepareManualSearch(conversationId, manual.criteria, key, signal)}
        onBusyChange={setConfirming} onAccepted={onSearchAccepted} />
    </div>}
    {reply && Boolean(reply.proposal || reply.cityChoices?.length || reply.conflictingFields?.length) && <div className="search-clarification__reply">
      {Boolean(reply.conflictingFields?.length) && <p>
        Требуют уточнения: {reply.conflictingFields?.map(field => fieldLabels[field] ?? field).join(', ')}.
      </p>}
      {reply.cityChoices?.map(group => <div className="search-condition-cities" key={group.role}>
        <p>{group.role === 'ORIGIN' ? 'Выберите город вылета' : 'Выберите город назначения'}</p>
        {group.cities.map(city => <button key={city.id} type="button" className="button secondary"
          disabled={sending || confirming} onClick={() => chooseCity(group.role, city)}>{city.name} · {city.countryCode}</button>)}
      </div>)}
      {reply.proposal && !recommendation && <>
        <p>
          Даты: {localDate(reply.proposal.criteria.outboundDate)} → {localDate(reply.proposal.criteria.returnDate)}.
          Взрослых: {reply.proposal.criteria.adults}. Бюджет: {priceLabel(reply.proposal.criteria.budget)}.
        </p>
        {reply.proposal.replan && <p>Предложение: заменить только обратный рейс на вылет {windows[reply.proposal.replan.inboundDepartureWindow]}.
          {reply.proposal.replan.keepStay && ' Жильё останется прежним.'}</p>}
        {matchesReplan ? <SearchConfirmation refresh={Boolean(reply?.assistantMessage.tools?.search_flights)}
          key={reply.assistantMessage.id}
          context={{ conversationId, proposalMessageId: reply.assistantMessage.id, proposal: reply.proposal }}
          previousSearchId={searchId}
          onBusyChange={setConfirming}
          onAccepted={onSearchAccepted}
        /> : <p role="status">Выбор карточки изменился. Вернитесь к исходной карточке или повторите уточнение.</p>}
      </>}
    </div>}
  </section>;
}
