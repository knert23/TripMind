import assert from 'node:assert/strict';
import test from 'node:test';
import { ApiError, createApi, CsrfUnavailableError } from '../src/shared/api/http.ts';

const json = (status: number, body: unknown, token?: string) => Response.json(body, {
  status, headers: token ? { 'X-CSRF-Token': token } : {},
});
const guest = (token?: string) => json(401, { code: 'AUTH_REQUIRED', message: 'Войдите' }, token);
const csrfFailure = () => json(403, { code: 'INVALID_CSRF', message: 'Обновите токен' });

function mockFetch(...replies: Response[]) {
  const calls: Array<{ url: string; init?: RequestInit }> = [];
  const mock: typeof fetch = async (input, init) => {
    calls.push({ url: String(input), init });
    const reply = replies.shift();
    assert.ok(reply, 'Unexpected request: ' + String(input));
    return reply;
  };
  return { api: createApi(mock), calls };
}
function tokenAt(calls: ReturnType<typeof mockFetch>['calls'], index: number) {
  return new Headers(calls[index].init?.headers).get('X-CSRF-Token');
}

test('GET демо не читает /me и не подставляет CSRF', async () => {
  const { api, calls } = mockFetch(json(200, { options: [] }));
  assert.deepEqual(await api.request('/demo/options'), { options: [] });
  assert.deepEqual(calls.map(c => c.url), ['/api/v1/demo/options']);
  assert.equal(calls[0].init?.credentials, 'same-origin');
  assert.equal(tokenAt(calls, 0), null);
});

test('гость получает токен из /me 401; логин и выход обновляют токен', async () => {
  const user = { id: 'one', email: 'tester@example.test' };
  const { api, calls } = mockFetch(guest('guest'), json(200, { profile: user }),
    json(200, user, 'owner'), new Response(null, { status: 204 }), guest('nextguest'),
    json(201, { id: 'guest-conversation' }));
  assert.deepEqual(await api.login({ email: user.email, password: 'demo-only' }), { profile: user });
  assert.equal(tokenAt(calls, 1), 'guest');
  await api.logout();
  assert.equal(tokenAt(calls, 3), 'owner');
  await api.request('/conversations', { method: 'POST' });
  assert.equal(tokenAt(calls, 5), 'nextguest');
  assert.deepEqual(calls.map(c => c.url), [
    '/api/v1/me', '/api/v1/auth/login', '/api/v1/me', '/api/v1/auth/logout',
    '/api/v1/me', '/api/v1/conversations',
  ]);
  assert.equal(calls[0].init?.cache, 'no-store');
});

test('403 INVALID_CSRF повторяется ровно раз и только с прежним ключом и телом', async () => {
  const { api, calls } = mockFetch(guest('old'), csrfFailure(), guest('fresh'), csrfFailure());
  await assert.rejects(api.request('/searches', {
    method: 'POST', body: { mode: 'SEARCH' }, idempotencyKey: 'fedcba98-7654-4231-a321-010203040506',
  }), (err: unknown) => err instanceof ApiError && err.status === 403);
  assert.equal(tokenAt(calls, 1), 'old');
  assert.equal(tokenAt(calls, 3), 'fresh');
  assert.equal(calls.length, 4);
  assert.equal(calls[1].init?.body, calls[3].init?.body);
  assert.equal(new Headers(calls[1].init?.headers).get('Idempotency-Key'),
    new Headers(calls[3].init?.headers).get('Idempotency-Key'));
});

test('без ключа не повторяет изменение; следующее действие обновляет токен', async () => {
  const { api, calls } = mockFetch(guest('old'), csrfFailure(), guest('fresh'), json(201, {}));
  await assert.rejects(api.request('/trips', { method: 'POST', body: {} }), ApiError);
  assert.equal(calls.length, 2);
  await api.request('/trips', { method: 'POST', body: {} });
  assert.equal(tokenAt(calls, 3), 'fresh');
});

test('не отправляет изменяющий запрос без токена и отклоняет пути за API', async () => {
  const { api, calls } = mockFetch(guest());
  await assert.rejects(api.request('/conversations', { method: 'POST' }), CsrfUnavailableError);
  await assert.rejects(api.request('//evil.example/path'), TypeError);
  await assert.rejects(api.request('/../other'), TypeError);
  await assert.rejects(api.request('/%2e%2e/other'), TypeError);
  assert.equal(calls.length, 1);
});

test('неверный пароль сохраняет гостевую сессию', async () => {
  const { api, calls } = mockFetch(guest('guest'),
    json(401, { code: 'INVALID_CREDENTIALS', message: 'Неверный пароль' }), json(201, {}));
  await assert.rejects(api.login({ email: 'invalid@example.test', password: 'not-current' }), ApiError);
  await api.request('/conversations', { method: 'POST' });
  assert.deepEqual(calls.map(c => c.url), ['/api/v1/me', '/api/v1/auth/login', '/api/v1/conversations']);
  assert.equal(tokenAt(calls, 2), 'guest');
});
