import { useEffect, useState } from 'react';
import { Link, useParams, useSearchParams } from 'react-router';
import map from '../../prototype/assets/walk.svg';
import { useSession } from '../features/auth/session';
import { WalkView } from '../features/walk/WalkView';
import { getLiveWalk, getSavedWalk, walkId, walkReturnPath, type WalkData } from '../features/walk/api';

type View = { state: 'loading' | 'error' } | { state: 'ready'; walk: WalkData | null };

function RequestWalk({ searchId, optionId, tripId }: { searchId: string; optionId: string; tripId: string | null }) {
  const [view, setView] = useState<View>({ state: 'loading' });
  const [attempt, setAttempt] = useState(0);
  useEffect(() => {
    const controller = new AbortController();
    void (tripId === null ? getLiveWalk(searchId, optionId, controller.signal)
      : getSavedWalk(tripId, searchId, optionId, controller.signal)).then(
      walk => { if (!controller.signal.aborted) setView({ state: 'ready', walk }); },
      () => { if (!controller.signal.aborted) setView({ state: 'error' }); },
    );
    return () => controller.abort();
  }, [searchId, optionId, tripId, attempt]);
  if (view.state === 'loading') return <p className="subtitle" role="status">Загружаем прогулку…</p>;
  if (view.state === 'error') return <div className="notice">
    <p role="alert">Не удалось открыть прогулку. Проверьте, доступен ли этот вариант.</p>
    <button type="button" className="button secondary" onClick={() => {
      setView({ state: 'loading' }); setAttempt(value => value + 1);
    }}>Попробовать снова</button>
  </div>;
  return 'walk' in view && view.walk ? <WalkView value={view.walk} /> : <p>В этой поездке прогулка не сохранена.</p>;
}

export function Walk() {
  const { searchId, optionId } = useParams();
  const [params] = useSearchParams();
  const trip = params.get('trip');
  const { session } = useSession();
  const returnTo = walkId(searchId) ? walkReturnPath(searchId, optionId, trip) : '/results';
  const liveRequest = searchId !== undefined || optionId !== undefined || trip !== null;
  return <div className="page">
    <Link className="back" to={returnTo}>← К вариантам</Link>
    <h1>Прогулка</h1>
    {!liveRequest ? <>
      <p className="subtitle">Пример прогулки по Старому городу Стамбула.</p>
      <figure className="walk">
        <img src={map} alt="Карта примерной прогулки по Старому городу Стамбула" />
        <figcaption>Карта: Geoapify, OpenFreeMap, OpenMapTiles и участники OpenStreetMap.</figcaption>
      </figure>
    </> : !walkId(searchId) || !walkId(optionId) || (trip !== null && !walkId(trip)) ?
      <p className="subtitle" role="alert">Вариант прогулки не найден.</p>
      : session.status === 'loading' ?
        <p className="subtitle" role="status">Проверяем сессию…</p>
        : trip !== null && session.status !== 'member' ? <div className="notice">
          <p>Войдите, чтобы открыть сохранённую прогулку.</p>
          <Link className="button secondary" to="/login" state={{ returnTo: '/walk/' + searchId + '/' + optionId + '?trip=' + trip }}>
            Войти
          </Link>
        </div>
        : <RequestWalk key={(session.status === 'member' ? session.profile.id : session.status) + '/' +
          searchId + '/' + optionId + '/' + trip} searchId={searchId} optionId={optionId} tripId={trip} />}
    {walkId(trip) && session.status === 'member' &&
      <Link className="back" to={'/profile?trip=' + trip}>← К сохранённой поездке</Link>}
  </div>;
}
