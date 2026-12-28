import { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState, type ReactNode } from 'react';
import { useLocation } from 'react-router';
import { api, type AuthResult, type Profile } from '../../shared/api/http';

type Session = { status: 'loading' | 'guest' | 'unavailable' } | { status: 'member'; profile: Profile };
type SessionContext = {
  session: Session;
  refresh: () => Promise<void>;
  enter: (kind: 'login' | 'register', credentials: { email: string; password: string; guestConversationId?: string }) => Promise<AuthResult>;
  leave: () => Promise<void>;
};
const Context = createContext<SessionContext | null>(null);

export function SessionProvider({ children }: { children: ReactNode }) {
  const [session, setSession] = useState<Session>({ status: 'loading' });
  const { pathname } = useLocation();
  const version = useRef(0);
  const changing = useRef(false);

  const refresh = useCallback(async () => {
    if (changing.current) return;
    const pending = ++version.current;
    try {
      const profile = await api.getSession();
      if (version.current === pending) setSession(profile ? { status: 'member', profile } : { status: 'guest' });
    } catch {
      if (version.current === pending) setSession({ status: 'unavailable' });
    }
  }, []);

  useEffect(() => { void refresh(); }, [pathname, refresh]);

  useEffect(() => {
    const handleReturn = () => {
      if (document.visibilityState === 'visible') void refresh();
    };
    window.addEventListener('focus', handleReturn);
    window.addEventListener('pageshow', handleReturn);
    document.addEventListener('visibilitychange', handleReturn);
    const unsubscribe = api.onSessionLost(() => {
      if (!changing.current) {
        ++version.current;
        setSession({ status: 'guest' });
      }
    });
    return () => {
      ++version.current;
      unsubscribe();
      window.removeEventListener('focus', handleReturn);
      window.removeEventListener('pageshow', handleReturn);
      document.removeEventListener('visibilitychange', handleReturn);
    };
  }, [refresh]);

  const enter = useCallback<SessionContext['enter']>(async (kind, credentials) => {
    ++version.current;
    changing.current = true;
    try {
      const result = await api[kind](credentials);
      setSession({ status: 'member', profile: result.profile });
      return result;
    } finally {
      changing.current = false;
    }
  }, []);

  const leave = useCallback(async () => {
    ++version.current;
    changing.current = true;
    try {
      await api.logout();
      setSession({ status: 'guest' });
    } catch (error) {
      // Старый CSRF означает, что надо проверить сессию, а не считать выход успешным.
      changing.current = false;
      await refresh();
      throw error;
    } finally {
      changing.current = false;
    }
  }, [refresh]);

  const value = useMemo(() => ({ session, refresh, enter, leave }), [session, refresh, enter, leave]);
  return <Context.Provider value={value}>{children}</Context.Provider>;
}

export function useSession() {
  const context = useContext(Context);
  if (!context) throw new Error('TripMind: отсутствует SessionProvider.');
  return context;
}
