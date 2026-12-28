import { Link, useLocation, useNavigate } from 'react-router';
import { useEffect, useRef, useState, type FormEvent } from 'react';
import { api, ApiError } from '../shared/api/http';
import { bookmarkIntent, bookmarkReturn, saveTrip, savedResultPath } from '../features/bookmarks/api';
import { useSession } from '../features/auth/session';
import '../features/auth/auth.css';

export function Auth() {
  const location = useLocation();
  const navigate = useNavigate();
  const { session, enter } = useSession();
  const [mode, setMode] = useState<'login' | 'register'>('login');
  const [email, setEmail] = useState('');
  const [password, setPassword] = useState('');
  const pending = useRef(false);
  const active = useRef(true);
  const saving = useRef<AbortController | undefined>(undefined);
  useEffect(() => {
    active.current = true;
    return () => { active.current = false; saving.current?.abort(); };
  }, []);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string>();

  // В состоянии маршрута сохраняем только известный внутренний путь подбора.
  const candidate: unknown = location.state?.returnTo;
  const intent = bookmarkIntent(location.state?.bookmarkIntent);
  const safeBack = typeof candidate === 'string' &&
    /^\/(?:results|walk)(?:\/[a-zA-Z0-9_-]+){0,2}(?:\?[^#\r\n]*)?(?:#[^\r\n]*)?$/.test(candidate)
    ? candidate : undefined;
  const returnTo = intent ? bookmarkReturn(intent) : safeBack;

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (pending.current) return;
    pending.current = true;
    setBusy(true);
    setError(undefined);
    try {
      const result = await enter(mode, { email: email.trim(), password,
        ...(intent && { guestConversationId: intent.conversationId }),
      });
      if (!active.current) return;
      setPassword('');
      if (!intent) {
        void navigate(returnTo ?? '/profile', { replace: true });
        return;
      }
      if (result.transferredConversationId !== intent.conversationId) {
        void navigate(bookmarkReturn(intent), {
          replace: true, state: { bookmarkIssue: 'Вход выполнен, но перенос этого диалога не подтверждён. Закладка не сохранена.' },
        });
        return;
      }
      const controller = new AbortController();
      saving.current = controller;
      try {
        // При входе старый CSRF уже сброшен. Не сохраняем без проверки новой сессии.
        const profile = await api.getSession();
        if (controller.signal.aborted) return;
        if (profile?.id !== result.profile.id) throw new Error('Новая сессия не подтверждена.');
        const trip = await saveTrip(intent, controller.signal);
        if (!controller.signal.aborted) {
          void navigate(savedResultPath(trip), { replace: true });
        }
      } catch {
        if (!controller.signal.aborted) void navigate(bookmarkReturn(intent), {
          replace: true, state: { bookmarkIssue: 'Вход и перенос диалога выполнены. Сохранение не подтверждено: проверьте закладку и при необходимости нажмите «Сохранить» снова.' },
        });
      } finally {
        if (saving.current === controller) saving.current = undefined;
      }
    } catch (failure) {
      if (!active.current) return;
      setPassword('');
      if (failure instanceof ApiError && failure.problem?.code === 'INVALID_CSRF') {
        setError('Сессия обновилась. Введите пароль и повторите попытку.');
      } else {
        setError(failure instanceof ApiError
          ? failure.message : 'Не удалось связаться с сервером. Повторите попытку.');
      }
    } finally {
      pending.current = false;
      if (active.current) setBusy(false);
    }
  }

  return <div className="page auth-page">
    {intent && returnTo
      ? <button className="button secondary back" type="button" disabled={busy}
          onClick={() => void navigate(returnTo, { replace: true })}>Отмена</button>
      : <Link className="back" to={returnTo ?? '/'}>{returnTo ? '← К подбору' : '← К планированию'}</Link>}
    <h1>{mode === 'register' ? 'Регистрация' : 'Войти'}</h1>
    {intent && <p className="subtitle">
      После входа перенесём только этот диалог и сохраним выбранный вариант.
      Другие гостевые диалоги не перенесутся. Если отменить, этот подбор останется доступен гостю.
    </p>}
    {session.status === 'member'
      ? <p className="subtitle">Вы уже вошли. <Link to="/profile">Открыть профиль</Link></p>
      : <>
        <p className="subtitle">Войдите в аккаунт, чтобы возвращаться к поездкам и диалогам.</p>
        <form className="auth-form" onSubmit={submit} aria-busy={busy}>
          <label>Электронная почта
            <input name="email" type="email" autoComplete="email" required maxLength={254}
              value={email} onChange={event => setEmail(event.target.value)} disabled={busy} />
          </label>
          <label>Пароль
            <input key={mode} name="password" type="password" required maxLength={128}
              minLength={mode === 'register' ? 8 : 1}
              autoComplete={mode === 'register' ? 'new-password' : 'current-password'}
              value={password} onChange={event => setPassword(event.target.value)} disabled={busy} />
          </label>
          {mode === 'register' && <p className="auth-hint">Не менее 8 символов.</p>}
          {error && <p className="auth-error" role="alert">{error}</p>}
          <button className="button primary" type="submit" disabled={busy}>
            {busy ? 'Подождите…' : mode === 'register' ? 'Создать аккаунт' : 'Войти'}
          </button>
        </form>
        <button className="auth-switch" type="button" disabled={busy} onClick={() => {
          setError(undefined);
          setPassword('');
          setMode(mode === 'register' ? 'login' : 'register');
        }}>{mode === 'register' ? 'Уже есть аккаунт? Войти' : 'Нет аккаунта? Зарегистрироваться'}</button>
      </>}
  </div>;
}
