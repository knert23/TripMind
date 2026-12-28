import { Link, useNavigate, useSearchParams } from 'react-router';
import { useState } from 'react';
import { useSession } from '../features/auth/session';
import '../features/auth/auth.css';
import { ProfileContent } from '../features/profile/ProfileContent';

export function Profile() {
  const { session, leave, refresh } = useSession();
  const navigate = useNavigate();
  const [params] = useSearchParams();
  const savedDetail = session.status === 'member' && params.has('trip') && !params.has('conversation');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState(false);

  async function signOut() {
    if (busy) return;
    setBusy(true);
    setError(false);
    try {
      await leave();
      navigate('/login', { replace: true });
    } catch {
      setError(true);
    } finally {
      setBusy(false);
    }
  }

  return <div className={'page auth-page' + (savedDetail ? ' saved-trip-page' : '')}>
    <Link className="back" to="/">← К планированию</Link>
    <h1>Профиль</h1>
    {session.status === 'loading' && <p className="subtitle" role="status">Проверяем сессию…</p>}
    {session.status === 'unavailable' && <>
      <p className="subtitle" role="status">Не удалось проверить сессию. Данные профиля скрыты.</p>
      <button className="button secondary" onClick={() => void refresh()}>Повторить</button>
    </>}
    {session.status === 'guest' && <>
      <p className="subtitle">Войдите, чтобы открыть личный кабинет. Возможно, срок сессии истёк.</p>
      <Link className="button primary" to="/login">Войти</Link>
    </>}
    {session.status === 'member' && <>
      <p className="subtitle auth-email">{session.profile.email}</p>
      {error && <p className="auth-error" role="alert">Не удалось завершить сессию. Повторите попытку.</p>}
      <button className="button secondary" disabled={busy} onClick={() => void signOut()}>
        {busy ? 'Выходим…' : 'Выйти'}
      </button>
      <ProfileContent key={session.profile.id} />
    </>}
  </div>;
}
