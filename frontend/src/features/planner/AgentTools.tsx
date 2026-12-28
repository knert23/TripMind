import { useState } from 'react';
import { api } from '../../shared/api/http';
import type { PlannerResponse } from './api';
import { ProjectedMap } from '../walk/WalkView';
import type { WalkData } from '../walk/api';
import './agent.css';

type Offer = { name: string; detail: string; amount: number; currency: string; balance?: number };
type Output = Partial<WalkData> & { demo?: boolean; warning?: string; cached?: boolean; rows?: Offer[];
  from?: string; to?: string; city?: string; adults?: number };
export type ToolResults = Record<string, Output | string | ToolResults[]>;
const labels: Record<string,string> = {
  search_flights:'Авиабилеты туда и обратно', search_hotels:'Отели', search_apartments:'Апартаменты',
  build_route:'Пешая прогулка', search_places:'Интересные места', get_weather:'Погода',
  compare_options:'Перелёт и жильё', calculate_budget:'Стоимость поездки',
};

export async function runTools(chat: string, reply: PlannerResponse, signal: AbortSignal,
  progress: (value: string) => void): Promise<ToolResults | undefined> {
  if (!reply.criteriaDraft?.destinationCityId || reply.action === 'REFUSE' || reply.proposal?.replan ||
    reply.conflictingFields?.length || reply.cityChoices?.length) return;
  const path='/conversations/'+encodeURIComponent(chat)+'/tools/'+encodeURIComponent(reply.assistantMessage.id);
  const cancel=()=>{ void api.request(path,{method:'DELETE'}).catch(()=>{}); };
  signal.addEventListener('abort',cancel,{once:true});
  progress('Проверяю условия поездки');
  try {
    const response=await api.stream(path,signal);
    if (!response.ok || !response.body) throw Error();
    const reader=response.body.pipeThrough(new TextDecoderStream()).getReader();
    let buffer='';
    for (;;) {
      const part=await reader.read();
      if (part.done) break;
      buffer+=part.value;
      const events=buffer.split('\n\n');
      buffer=events.pop() ?? '';
      for (const item of events) {
        const [event,line]=item.split('\n');
        if (!line?.startsWith('data: ')) continue;
        const value=JSON.parse(line.slice(6));
        if (event==='event: result') return value;
        if (event==='event: progress') progress(value);
      }
    }
    throw Error();
  } catch {
    return {notice:signal.aborted?'Подбор остановлен.':'Не удалось завершить подбор. Условия сохранены.'};
  } finally {
    signal.removeEventListener('abort',cancel);
    progress('');
  }
}

function Card({name,data}:{name:string;data:Output}) {
  const [active,select]=useState<number>();
  return <section className="agent-card">
    <strong>{labels[name]}</strong>
    {data.demo && <mark>Учебный пример · данные не актуальны</mark>}
    {data.cached && <small>Из недавнего поиска</small>}
    {data.city && <small>{data.city} · {data.from} — {data.to} · взрослых {data.adults}</small>}
    {data.warning && <p>{data.warning}</p>}
    {data.rows?.map((row,i)=><div className="agent-row" key={i}>
      <span>{row.name}<small>{row.detail.replace(/T(?=\d)/g,' ')}</small></span>
      <strong>{row.amount.toLocaleString('ru-RU')} {row.currency}
        {row.balance!==undefined && <small>{row.balance<0?'Сверх бюджета':'Остаток'} {Math.abs(row.balance).toLocaleString('ru-RU')}</small>}
      </strong>
    </div>)}
    {data.weather?.map(day=><p key={day.date}>{day.date} · {day.minCelsius}…{day.maxCelsius} °C</p>)}
    {data.walkingSeconds!=null && <p>{Math.round(data.walkingSeconds/60)} мин пешком без остановок · {Math.round(data.distanceMeters??0)} м</p>}
    {!!data.stops?.length && <>
      <ProjectedMap stops={data.stops} geometry={data.geometry} active={active} select={select}/>
      {data.stops.map(stop=><button type="button" key={stop.placeId} aria-pressed={active===stop.index}
        onClick={()=>select(stop.index)}>{stop.index}. {stop.name}</button>)}
    </>}
  </section>;
}

export function answerText(message: PlannerResponse['assistantMessage']) {
  const tools=message.tools;
  if (tools?.build_route) return 'Пеший маршрут для выбранного города';
  if (tools?.search_places) return 'Места в городе назначения';
  if (tools?.get_weather) return 'Прогноз на даты поездки';
  if (tools?.get_trip_options) return 'Вот что сохранилось в этом диалоге.';
  if (tools?.compare_options || tools?.calculate_budget) return 'Сравнение перелёта и проживания за всю группу';
  if (tools?.search_flights || tools?.search_hotels || tools?.search_apartments) return 'Результаты подбора';
  return message.text;
}

export function AgentCards({tools}:{tools?:ToolResults}) {
  if (!tools || !Object.keys(tools).length) return null;
  return <div className="agent-cards">
    {Object.entries(tools).map(([key,data])=>typeof data==='string'?<p key={key}>{data}</p>:
      Array.isArray(data)?<details key={key}><summary>Предыдущие результаты · цены могли измениться</summary>
        {data.map((item,i)=><AgentCards key={i} tools={item}/>)}</details>:
      <Card key={key} name={key} data={data}/>)}
  </div>;
}
