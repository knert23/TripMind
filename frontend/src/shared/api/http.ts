export interface Profile {
  id: string;
  email: string;
}

export interface FieldError {
  field: string;
  code: string;
  message: string;
}

export interface Problem {
  code: string;
  message: string;
  fieldErrors?: FieldError[];
}

interface Credentials {
  email: string;
  password: string;
  guestConversationId?: string;
}

export interface AuthResult {
  profile: Profile;
  transferredConversationId?: string;
}

export class ApiError extends Error {
  readonly status: number;
  readonly problem?: Problem;

  constructor(status: number, problem?: Problem) {
    super(problem?.message ?? 'Сервер не смог обработать запрос.');
    this.status = status;
    this.problem = problem;
    this.name = 'ApiError';
  }
}

export class CsrfUnavailableError extends Error {
  constructor() {
    super('Не удалось получить токен сессии. Обновите страницу или повторите попытку.');
    this.name = 'CsrfUnavailableError';
  }
}

type RequestOptions = {
  method?: 'GET' | 'POST' | 'DELETE';
  body?: unknown;
  signal?: AbortSignal;
  cache?: RequestCache;
  idempotencyKey?: string;
};

const prefix = '/api/v1';

function apiPath(path: string): string {
  if (!path.startsWith('/') || path.startsWith('//') || path.includes('\\') ||
      path.includes('#') || /(?:^|\/)(?:\.{1,2}|%2e)(?:\/|$|\?)/i.test(path.split('?')[0])) {
    throw new TypeError('Ожидается путь внутри /api/v1.');
  }
  const url = new URL(prefix + path, 'https://tripmind.invalid');
  if (!url.pathname.startsWith(prefix + '/')) {
    throw new TypeError('Ожидается путь внутри /api/v1.');
  }
  return url.pathname + url.search;
}

async function serverError(response: Response) {
  let problem: Problem | undefined;
  if (response.headers.get('Content-Type')?.includes('json')) {
    const data: unknown = await response.json().catch(() => undefined);
    if (data && typeof data === 'object' && 'code' in data && 'message' in data &&
        typeof data.code === 'string' && typeof data.message === 'string') {
      problem = data as Problem;
    }
  }
  return new ApiError(response.status, problem);
}

export function createApi(fetcher: typeof fetch = globalThis.fetch.bind(globalThis)) {
  let csrfToken: string | undefined;
  let pending: Promise<Profile | null> | undefined;
  let sessionVersion = 0;
  const sessionLost = new Set<() => void>();

  function readSession(): Promise<Profile | null> {
    if (pending) return pending;
    const version = sessionVersion;
    const inspecting = (async () => {
      const res = await fetcher(prefix + '/me', {
        credentials: 'same-origin',
        cache: 'no-store',
        headers: { Accept: 'application/json' },
      });
      if (!res.ok && res.status !== 401) throw await serverError(res);
      if (version !== sessionVersion) return readSession();
      csrfToken = res.headers.get('X-CSRF-Token') ?? undefined;
      return res.status === 401 ? null : await res.json() as Profile;
    })();
    pending = inspecting;
    const clear = () => { if (pending === inspecting) pending = undefined; };
    void inspecting.then(clear, clear);
    return inspecting;
  }

  function clearSession() {
    sessionVersion++;
    csrfToken = undefined;
    pending = undefined;
  }

  async function ensureCsrf(): Promise<string> {
    if (!csrfToken) await readSession();
    if (!csrfToken) throw new CsrfUnavailableError();
    return csrfToken;
  }

  async function request<T>(path: string, options: RequestOptions = {}): Promise<T> {
    const url = apiPath(path);
    const { method = 'GET', body, idempotencyKey, signal, cache } = options;
    const unsafe = method === 'POST' || method === 'DELETE';
    const payload = body === undefined ? undefined : JSON.stringify(body);
    const sessionChange = method === 'POST' && ['/auth/login', '/auth/logout', '/auth/register'].includes(path);
    const initialVersion = sessionVersion;

    function send(token?: string) {
      const headers = new Headers({ Accept: 'application/json' });
      if (payload !== undefined) headers.set('Content-Type', 'application/json');
      if (token) headers.set('X-CSRF-Token', token);
      if (idempotencyKey) headers.set('Idempotency-Key', idempotencyKey);
      return fetcher(url, { method, headers, body: payload, signal, cache, credentials: 'same-origin' });
    }

    const token = unsafe ? await ensureCsrf() : undefined;
    let response = await send(token);
    if (!response.ok) {
      const failure = await serverError(response);
      if (unsafe && initialVersion === sessionVersion && failure.status === 403 &&
          failure.problem?.code === 'INVALID_CSRF') {
        if (csrfToken === token) clearSession();
        // Повторы изменяющих запросов допустимы только с исходным ключом идемпотентности.
        if (!idempotencyKey) throw failure;
        response = await send(await ensureCsrf());
        if (!response.ok) {
          if (response.status === 401 && !sessionChange) notifySessionLost();
          throw await serverError(response);
        }
      } else {
        if (failure.status === 401 && !sessionChange && initialVersion === sessionVersion) notifySessionLost();
        throw failure;
      }
    }
    if (sessionChange) {
      clearSession();
      // Вход/выход уже прошёл: временная ошибка обновления не меняет его исход.
      void readSession().catch(() => undefined);
    }
    return response.status === 204 ? undefined as T : await response.json() as T;
  }

  function notifySessionLost() {
    clearSession();
    sessionLost.forEach(listener => listener());
  }

  return {
    request,
    async stream(path: string, signal: AbortSignal) {
      return fetcher(apiPath(path), {method:'POST', signal, credentials:'same-origin',
        headers:{Accept:'text/event-stream','X-CSRF-Token':await ensureCsrf()}});
    },
    onSessionLost(callback: () => void) {
      sessionLost.add(callback);
      return () => { sessionLost.delete(callback); };
    },
    getSession: readSession,
    clearSession,
    login: (body: Credentials) => request<AuthResult>('/auth/login', { method: 'POST', body }),
    register: (body: Credentials) => request<AuthResult>('/auth/register', { method: 'POST', body }),
    logout: () => request<void>('/auth/logout', { method: 'POST' }),
  };
}

export const api = createApi();
