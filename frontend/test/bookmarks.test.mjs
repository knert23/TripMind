import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { readFile, writeFile } from 'node:fs/promises';
import { join } from 'node:path';
import test from 'node:test';
import { chromium } from 'playwright-core';
import { localOnly } from './support/acceptance-browser.mjs';

const origin = process.env.TRIPMIND_TEST_URL;
const pruneDir = process.env.TRIPMIND_T17_PRUNE_DIR;
const restartState = process.env.TRIPMIND_T18_STATE_FILE;
const password = 'local-bookmarks-password-17';
const browserOptions = process.env.TRIPMIND_CHROME_PATH
  ? { executablePath: process.env.TRIPMIND_CHROME_PATH } : { channel: 'chrome' };
const uuid = /^[0-9a-f-]{36}$/u;
const normal = text => text.replace(/\s+/gu, ' ').trim();
const pathAt = (url, path) => new URL(url).pathname === path;
const wait = ms => new Promise(resolve => setTimeout(resolve, ms));
const api = path => origin + '/api/v1' + path;

async function csrf(context, status) {
  const who = await context.request.get(api('/me'));
  assert.equal(who.status(), status);
  const token = who.headers()['x-csrf-token'];
  assert.ok(token);
  return { 'X-CSRF-Token': token };
}

async function guestSearch(page, prompt) {
  await page.goto(origin);
  const form = page.getByRole('region', { name: 'Параметры поездки' });
  await form.getByRole('textbox', { name: 'Описание поездки' }).fill(prompt);
  await form.getByRole('button', { name: 'Указать вручную' }).click();
  await form.getByLabel('Взрослые').fill('2');
  await form.getByLabel('Заезд', { exact: true }).fill('2027-06-10');
  await form.getByLabel('Выезд', { exact: true }).fill('2027-06-17');
  await form.getByRole('spinbutton', { name: 'Общий бюджет' }).fill('1200');
  await form.getByRole('combobox', { name: 'Валюта' }).selectOption('USD');
  await form.getByRole('button', { name: 'Сохранить', exact: true }).click();
  const created = page.waitForResponse(res => res.request().method() === 'POST' && pathAt(res.url(), '/api/v1/searches'));
  await form.getByRole('button', { name: 'Подтвердить и запустить подбор' }).click();
  const response = await created;
  assert.equal(response.status(), 202);
  const result = await response.json();
  await page.waitForURL(origin + '/results/' + result.id);
  const cards = page.getByTestId('search-option');
  await cards.nth(2).waitFor();
  const live = await page.request.get(api('/searches/' + result.id));
  assert.equal(live.status(), 200);
  const options = (await live.json()).options;
  assert.deepEqual(options.map(option => option.price.total.amount), [950, 1088, 1134.9]);
  return { ...result, options, prompt };
}

function saveA2(page) {
  return page.getByTestId('search-option').nth(1).getByRole('button', { name: 'Сохранить: Дневное возвращение' });
}

async function beginAuth(page) {
  await saveA2(page).click();
  await page.waitForURL(origin + '/login');
  await page.getByText('После входа перенесём только этот диалог и сохраним выбранный вариант.', { exact: false }).waitFor();
}

async function fillLogin(page, email, pass) {
  await page.getByLabel('Электронная почта').fill(email);
  await page.getByLabel('Пароль', { exact: true }).fill(pass);
}

async function complete(context, page, account, search, mode) {
  const returning = page.waitForResponse(response => response.request().method() === 'POST' && pathAt(response.url(), '/api/v1/auth/' + mode));
  const saving = page.waitForResponse(response => response.request().method() === 'POST' && pathAt(response.url(), '/api/v1/trips'));
  const timeline = [];
  const observe = request => timeline.push({ path: new URL(request.url()).pathname, method: request.method() });
  page.on('request', observe);
  try {
    await fillLogin(page, account.email, account.password);
    await page.getByRole('button', { name: mode === 'register' ? 'Создать аккаунт' : 'Войти', exact: true }).click();
    const auth = await returning;
    assert.equal(auth.status(), mode === 'register' ? 201 : 200, await auth.text());
    const transfer = await auth.json();
    assert.equal(transfer.transferredConversationId, search.conversationId);
    assert.deepEqual(auth.request().postDataJSON(), {
      email: account.email, password: account.password, guestConversationId: search.conversationId,
    });
    const saved = await saving;
    assert.equal(saved.status(), 201, await saved.text());
    const trip = await saved.json();
    assert.match(trip.id, uuid);
    assert.deepEqual(saved.request().postDataJSON(), { searchId: search.id, optionId: search.options[1].id });
    assert.equal(trip.sourceOptionId, search.options[1].id);
    assert.equal(trip.conversationId, search.conversationId);
    const loginToken = (await auth.request().allHeaders())['x-csrf-token'];
    const saveToken = (await saved.request().allHeaders())['x-csrf-token'];
    assert.ok(loginToken && saveToken && loginToken !== saveToken);
    const authIndex = timeline.findIndex(x => x.method === 'POST' && x.path === '/api/v1/auth/' + mode);
    const saveIndex = timeline.findIndex(x => x.method === 'POST' && x.path === '/api/v1/trips');
    assert.ok(timeline.slice(authIndex + 1, saveIndex).some(x => x.method === 'GET' && x.path === '/api/v1/me'));
    const url = origin + '/results/' + search.id + '?trip=' + trip.id;
    await page.waitForURL(url);
    const selected = page.locator('[data-bookmark-selected="true"]');
    await selected.getByRole('heading', { name: 'Дневное возвращение' }).waitFor();
    assert.equal(await selected.count(), 1);
    assert.equal(await selected.getByRole('button', { name: 'Сохранено: Дневное возвращение' }).getAttribute('aria-pressed'), 'true');
    await page.getByText('Сохранено: 1', { exact: true }).waitFor();
    await page.reload();
    await selected.getByRole('heading', { name: 'Дневное возвращение' }).waitFor();
    await page.getByText('Сохранено: 1', { exact: true }).waitFor();
    assert.equal(timeline.filter(x => x.method === 'POST' && x.path === '/api/v1/trips').length, 1);
    const stored = await context.request.get(api('/trips'));
    assert.equal(stored.status(), 200);
    assert.deepEqual((await stored.json()).map(record => record.id), [trip.id]);
    return trip;
  } finally { page.off('request', observe); }
}

async function profileLinks(page, trip, search) {
  await page.getByRole('main').getByRole('link', { name: 'Мои поездки', exact: true }).click();
  await page.getByRole('list', { name: 'Сохранённые поездки' }).getByRole('link', { name: 'Дневное возвращение' }).click();
  const saved = page.getByRole('article', { name: 'Сохранённая поездка' });
  await saved.getByText('Итого за группу').waitFor();
  assert.equal(new URL(page.url()).searchParams.get('trip'), trip.id);
  assert.match(normal(await saved.innerText()), /1 088,00 USD/u);
  await saved.getByRole('link', { name: 'Открыть исходный подбор' }).click();
  await page.locator('[data-bookmark-selected="true"]').getByRole('heading', { name: 'Дневное возвращение' }).waitFor();
  await page.goto(origin + '/profile?conversation=' + search.conversationId);
  const chat = page.getByTestId('profile-conversation');
  await chat.getByText(search.prompt, { exact: true }).waitFor();
  await chat.getByRole('link', { name: /Открыть подбор от/ }).click();
  await page.waitForURL(origin + '/results/' + search.id + '?conversation=' + search.conversationId);
  await page.getByTestId('search-option').nth(2).waitFor();
}

async function pruneAndCheckSnapshots(context, page, trip, search) {
  if (!pruneDir) return;
  // Отдельный подтверждённый выбор в чате сохраняет снимок всей выдачи в истории.
  const conversation = api('/conversations/' + search.conversationId + '/messages');
  const selected = await context.request.post(conversation, {
    headers: { ...await csrf(context, 200), 'Idempotency-Key': randomUUID() },
    data: { text: 'Посмотрим второй вариант', selectedOption: { searchId: search.id, optionId: search.options[1].id } },
  });
  assert.equal(selected.status(), 201);
  // Harness удаляет ровно этот проверочный поиск из изолированной PostgreSQL.
  await writeFile(join(pruneDir, 'request-id'), search.id + '\n', { flag: 'wx', mode: 0o600 });
  let done = false;
  for (let i = 0; i < 80; i++) {
    try {
      done = (await readFile(join(pruneDir, 'deleted-id'), 'utf8')).trim() === search.id;
      if (done) break;
    } catch (error) { if (error.code !== 'ENOENT') throw error; }
    await wait(100);
  }
  assert.equal(done, true, 'Harness не подтвердил удаление временной выдачи');
  assert.equal((await context.request.get(api('/searches/' + search.id))).status(), 404);
  const creates = [];
  page.on('request', request => { if (request.method() === 'POST') creates.push(request.url()); });
  await page.goto(origin + '/profile?trip=' + trip.id);
  await page.getByRole('link', { name: 'Открыть исходный подбор' }).click();
  const saved = page.getByRole('region', { name: 'Сохранённый снимок' });
  await saved.getByRole('heading', { name: 'Дневное возвращение' }).waitFor();
  assert.match(normal(await saved.innerText()), /1 088,00 USD/u);
  assert.equal(await saved.getByTestId('search-option').count(), 1);
  assert.equal(await saved.getByRole('link', { name: 'Открыть прогулку' }).count(), 0);
  await page.getByText('Ниже сохранённый снимок выбранного варианта, цены не обновлялись.', { exact: false }).waitFor();

  await page.goto(origin + '/profile?conversation=' + search.conversationId);
  await page.getByTestId('profile-conversation').getByRole('link', { name: /Открыть подбор от/ }).click();
  await page.getByText('Ниже снимок, сохранённый в переписке; цены не обновлялись.', { exact: false }).waitFor();
  assert.equal(await page.getByTestId('search-option').count(), 3);
  assert.equal(creates.length, 0, 'Просмотр снимков не должен запускать поиск или новую закладку');
}

async function finishBeforeRestart(context, page, account, first, trip) {
  await page.goto(origin);
  const form = page.getByRole('region', { name: 'Параметры поездки' });
  const text = 'Во второй поездке хочу погулять по старому городу Антальи';
  await form.getByRole('textbox', { name: 'Описание поездки' }).fill(text);
  const created = page.waitForResponse(res => res.request().method() === 'POST' && pathAt(res.url(), '/api/v1/conversations'));
  await form.getByRole('button', { name: 'Отправить', exact: true }).click();
  const response = await created;
  assert.equal(response.status(), 201);
  const second = await response.json();
  await form.getByRole('region', { name: 'Ответ планировщика' }).getByRole('log').waitFor();
  const history = await context.request.get(api('/conversations'));
  assert.deepEqual((await history.json()).map(entry => entry.id), [second.id, first.conversationId]);
  const stored = await context.request.get(api('/trips'));
  assert.deepEqual((await stored.json()).map(entry => entry.id), [trip.id]);

  await page.goto(origin + '/profile');
  const out = page.waitForResponse(res => res.request().method() === 'POST' && pathAt(res.url(), '/api/v1/auth/logout'));
  await page.getByRole('button', { name: 'Выйти', exact: true }).click();
  assert.equal((await out).status(), 204);
  await page.waitForURL(origin + '/login');
  assert.equal((await context.request.get(api('/me'))).status(), 401);
  assert.equal((await context.request.get(api('/trips'))).status(), 401);
  await writeFile(restartState, JSON.stringify({ ...account, first, trip, second: { id: second.id, text } }),
    { flag: 'wx', mode: 0o600 });
}

test('T17: регистрация, вход, отмена и неверный пароль в реальном Spring/PostgreSQL',
  { skip: !origin && 'Требуются Vite preview и Spring test с отдельной PostgreSQL' }, async t => {
    const browser = await chromium.launch(browserOptions);
    try {
      await t.test('B1 через регистрацию: перенос только активного диалога, A2 один раз, ссылки и снимки', async () => {
        const context = await browser.newContext({ viewport: { width: 1360, height: 900 } });
        const noExternalRequests = await localOnly(context, origin);
        try {
          const page = await context.newPage();
          page.setDefaultTimeout(9000);
          const older = await guestSearch(page, 'Из Москвы в Стамбул, первый разговор');
          const current = await guestSearch(page, 'Из Москвы в Стамбул, второй активный разговор');
          assert.equal((await context.request.get(api('/conversations/' + older.conversationId))).status(), 200);
          await beginAuth(page);
          await page.getByRole('button', { name: 'Нет аккаунта? Зарегистрироваться' }).click();
          const trip = await complete(context, page, { email: 't17-' + randomUUID() + '@example.test', password },
            current, 'register');
          const histories = await context.request.get(api('/conversations'));
          assert.deepEqual((await histories.json()).map(x => x.id), [current.conversationId]);
          assert.equal((await context.request.get(api('/conversations/' + older.conversationId))).status(), 404);
          const repeat = await context.request.post(api('/trips'), {
            headers: await csrf(context, 200),
            data: { searchId: current.id, optionId: current.options[1].id },
          });
          assert.equal(repeat.status(), 200);
          assert.equal((await repeat.json()).id, trip.id);
          await profileLinks(page, trip, current);
          await pruneAndCheckSnapshots(context, page, trip, current);
          noExternalRequests();
        } finally { await context.close(); }
      });
      await t.test('B2 и B1 через вход: отмена и неверный пароль сохраняют гостевой подбор, затем перенос', async () => {
        const email = restartState ? 'e2e-traveler@example.test' : 't17-existing-' + randomUUID() + '@example.test';
        const seed = await browser.newContext();
        try {
          const registered = await seed.request.post(api('/auth/register'), {
            headers: await csrf(seed, 401), data: { email, password },
          });
          assert.equal(registered.status(), 201);
        } finally { await seed.close(); }

        const context = await browser.newContext({ viewport: { width: 390, height: 844 } });
        const noExternalRequests = await localOnly(context, origin);
        try {
          const page = await context.newPage();
          page.setDefaultTimeout(9000);
          const current = await guestSearch(page, 'Из Москвы в Стамбул, гостевой запрос');
          const reply = 'Черновик уточнения до входа';
          const text = page.getByRole('textbox', { name: 'Ваше уточнение' });
          await text.fill(reply);
          const saves = [];
          page.on('request', req => { if (req.method() === 'POST' && pathAt(req.url(), '/api/v1/trips')) saves.push(req); });
          await beginAuth(page);
          await page.getByRole('button', { name: 'Отмена', exact: true }).click();
          await page.waitForURL(origin + '/results/' + current.id);
          await text.waitFor();
          assert.equal(await text.inputValue(), reply);
          assert.equal(await page.getByTestId('search-option').count(), 3);
          assert.match(normal(await page.getByText(/Москва → Стамбул.*бюджет/).innerText()), /1 200,00 USD/u);
          await beginAuth(page);
          await fillLogin(page, email, 'invalid-password');
          const failed = page.waitForResponse(res => res.request().method() === 'POST' && pathAt(res.url(), '/api/v1/auth/login'));
          await page.getByRole('button', { name: 'Войти', exact: true }).click();
          assert.equal((await failed).status(), 401);
          await page.getByRole('alert').getByText('Неверный email или пароль.').waitFor();
          assert.equal(await page.getByLabel('Электронная почта').inputValue(), email);
          assert.equal((await context.request.get(api('/conversations/' + current.conversationId))).status(), 200);
          assert.equal(saves.length, 0);
          await page.getByRole('button', { name: 'Отмена', exact: true }).click();
          await text.waitFor();
          assert.equal(await text.inputValue(), reply);
          await beginAuth(page);
          const trip = await complete(context, page, { email, password }, current, 'login');
          assert.equal(saves.length, 1);
          const history = await context.request.get(api('/conversations'));
          assert.deepEqual((await history.json()).map(x => x.id), [current.conversationId]);
          if (restartState) await finishBeforeRestart(context, page, { email, password }, current, trip);
          noExternalRequests();
        } finally { await context.close(); }
      });
    } finally { await browser.close(); }
  });
