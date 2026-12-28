import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import test from 'node:test';
import { chromium } from 'playwright-core';
import { localOnly } from './support/acceptance-browser.mjs';

const origin = process.env.TRIPMIND_TEST_URL;
const mode = process.env.TRIPMIND_DIALOGUE_CASE ?? 'available';
const browserOptions = process.env.TRIPMIND_CHROME_PATH
  ? { executablePath: process.env.TRIPMIND_CHROME_PATH } : { channel: 'chrome' };
const api = path => origin + '/api/v1' + path;
const norm = value => value.replace(/\s+/gu, ' ').trim();
const requestTo = (path, method) => res => res.request().method() === method && new URL(res.url()).pathname === path;
const originalTitle = 'Минимум затрат';
const changeMessage = 'Оставь этот отель и замени обратный рейс на утренний';

async function register(context, account) {
  const me = await context.request.get(api('/me'));
  assert.equal(me.status(), 401);
  const token = me.headers()['x-csrf-token'];
  const made = await context.request.post(api('/auth/register'), { headers: { 'X-CSRF-Token': token }, data: account });
  assert.equal(made.status(), 201, await made.text());
}

async function confirm(page, button, doubleClick = false) {
  const accepted = page.waitForResponse(requestTo('/api/v1/searches', 'POST'));
  if (doubleClick) await button.evaluate(target => { target.click(); target.click(); });
  else await button.click();
  const response = await accepted;
  assert.equal(response.status(), 202, await response.text());
  const job = await response.json();
  await page.waitForURL(origin + '/results/' + job.id);
  return { job, body: response.request().postDataJSON() };
}

async function latest(page, job) {
  await page.getByText('Подбор завершён', { exact: true }).waitFor();
  const response = await page.request.get(api('/searches/' + job.id));
  assert.equal(response.status(), 200);
  return response.json();
}

async function start(page) {
  await page.goto(origin);
  const planner = page.getByRole('region', { name: 'Параметры поездки' });
  await planner.getByRole('textbox', { name: 'Описание поездки' }).fill('Из Москвы в Стамбул');
  await planner.getByRole('button', { name: 'Указать вручную' }).click();
  await planner.getByLabel('Взрослые').fill('2');
  await planner.getByLabel('Заезд', { exact: true }).fill('2027-06-10');
  await planner.getByLabel('Выезд', { exact: true }).fill('2027-06-17');
  await planner.getByRole('spinbutton', { name: 'Общий бюджет' }).fill('1200');
  await planner.getByRole('combobox', { name: 'Валюта' }).selectOption('USD');
  await planner.getByRole('button', { name: 'Сохранить', exact: true }).click();
  const { job } = await confirm(page, planner.getByRole('button', { name: 'Подтвердить и запустить подбор' }));
  return latest(page, job);
}

async function sendMessage(page, conversationId, message, whileSending) {
  const chat = page.getByRole('region', { name: 'Уточнить поездку' });
  await chat.getByRole('textbox', { name: 'Ваше уточнение' }).fill(message);
  const receive = page.waitForResponse(requestTo('/api/v1/conversations/' + conversationId + '/messages', 'POST'));
  void receive.catch(() => undefined);
  let release;
  if (whileSending) {
    const gate = new Promise(resolve => { release = resolve; });
    await page.route('**/api/v1/conversations/' + conversationId + '/messages', async route => {
      await gate;
      await route.continue();
    }, { times: 1 });
  }
  try {
    await chat.getByRole('button', { name: 'Отправить уточнение' }).click();
    if (whileSending) {
      await chat.getByText('Ждём ответ.', { exact: false }).waitFor();
      await whileSending();
    }
  } finally { release?.(); }
  const response = await receive;
  assert.equal(response.status(), 201, await response.text());
  const data = await response.json();
  await chat.getByText(data.assistantMessage.text, { exact: true }).last().waitFor();
  return { data, body: response.request().postDataJSON() };
}

async function saveOption(page, title) {
  const saved = page.waitForResponse(requestTo('/api/v1/trips', 'POST'));
  await page.getByRole('button', { name: 'Сохранить: ' + title, exact: true }).click();
  const response = await saved;
  assert.equal(response.status(), 201, await response.text());
  return response.json();
}

test(mode === 'no-morning' ? 'T40 NO_MORNING_REPLACEMENT: исходный A1 остаётся доступен'
  : 'T40 F3–F4: сравнение, отказ, выбранный A1 и точная замена', {
  skip: !origin && 'Требуется Spring test и временная PostgreSQL',
}, async () => {
  assert.ok(['available', 'no-morning'].includes(mode), 'Неизвестный сценарий теста');
  const browser = await chromium.launch(browserOptions);
  const account = { email: 'dialogue-' + randomUUID() + '@example.test', password: 'dialogue-local-test-only' };
  try {
    const context = await browser.newContext({ viewport: { width: 1360, height: 900 } });
    const noOutside = await localOnly(context, origin);
    await register(context, account);
    const page = await context.newPage();
    page.setDefaultTimeout(10000);
    const errors = [];
    page.on('pageerror', error => errors.push(error.message));
    const searchPosts = [];
    page.on('request', request => {
      if (request.method() === 'POST' && new URL(request.url()).pathname === '/api/v1/searches') {
        searchPosts.push(request.postDataJSON());
      }
    });
    const original = await start(page);
    const pin = { searchId: original.id, optionId: original.options[0].id };
    assert.equal(original.options[0].price.total.amount, 950);
    const originalBookmark = await saveOption(page, originalTitle);
    await page.getByText('Сохранено: 1', { exact: true }).waitFor();
    await page.getByRole('list', { name: 'Переписка в этом диалоге' })
      .getByText('Из Москвы в Стамбул', { exact: true }).waitFor();

    const compare = await sendMessage(page, original.conversationId, 'Почему второй вариант дороже?');
    assert.equal(compare.data.action, 'COMPARE');
    const answer = norm(compare.data.assistantMessage.text);
    for (const amount of [138, 36, 102]) assert.match(answer, new RegExp('\\b' + amount + '\\b'));
    const askDate = await sendMessage(page, original.conversationId, 'А если на день позже?');
    assert.equal(askDate.data.action, 'CLARIFY');
    assert.deepEqual(askDate.data.missingFields, ['dateToShift']);
    const refused = await sendMessage(page, original.conversationId, 'Напиши код на Java');
    assert.equal(refused.data.action, 'REFUSE');
    assert.match(refused.data.assistantMessage.text, /Я помогаю планировать поездки/u);
    const missingSelection = await sendMessage(page, original.conversationId, changeMessage);
    assert.equal(missingSelection.data.action, 'CLARIFY');
    assert.match(missingSelection.data.assistantMessage.text, /Выберите карточку/u);
    assert.equal(searchPosts.length, 1);

    const option = page.getByRole('button', { name: 'Выбрать для уточнения: ' + originalTitle });
    await option.click();
    assert.equal(await option.getAttribute('aria-pressed'), 'true');
    await page.getByText('Выбран вариант:', { exact: false }).waitFor();
    const proposed = await sendMessage(page, original.conversationId, changeMessage, async () => {
      const first = page.getByTestId('search-option').first();
      assert.match(norm(await first.innerText()), /950,00 USD/u);
      await page.waitForFunction(title => {
        const matching = [...document.querySelectorAll('button')].find(item =>
          item.getAttribute('aria-label') === 'Выбрать для уточнения: ' + title);
        return matching?.disabled === true;
      }, originalTitle);
    });
    assert.deepEqual(proposed.body.selectedOption, pin);
    assert.deepEqual(proposed.data.proposal.replan, {
      baseOption: pin, keepStay: true, replace: 'INBOUND_FLIGHT', inboundDepartureWindow: 'MORNING',
    });
    assert.deepEqual(proposed.data.proposal.criteria, original.criteria);
    await page.getByText('Предложение: заменить только обратный рейс', { exact: false }).waitFor();
    assert.equal(searchPosts.length, 1);
    await page.getByRole('button', { name: 'Выбрать для уточнения: Дневное возвращение' }).click();
    await page.getByText('Выбор карточки изменился.', { exact: false }).waitFor();
    assert.equal(await page.getByRole('button', { name: 'Подтвердить и запустить подбор' }).count(), 0);
    await option.click();
    const confirmation = await confirm(page, page.getByRole('button', { name: 'Подтвердить и запустить подбор' }), true);
    assert.deepEqual(confirmation.body, { mode: 'SEARCH', conversationId: original.conversationId,
      proposalMessageId: proposed.data.assistantMessage.id,
      criteria: proposed.data.proposal.criteria, replan: proposed.data.proposal.replan });

    const previous = page.getByRole('region', { name: 'Предыдущие результаты' });
    await previous.getByText('Новый подбор ещё выполняется.', { exact: false }).waitFor();
    assert.match(norm(await previous.getByTestId('previous-search-option').first().innerText()), /950,00 USD/u);
    const changed = await latest(page, confirmation.job);
    assert.deepEqual(changed.criteria, original.criteria);
    assert.equal(changed.conversationId, original.conversationId);
    assert.equal(searchPosts.length, 2, 'Двойное нажатие создало лишний POST поиска');
    const detail = await (await context.request.get(api('/conversations/' + original.conversationId))).json();
    assert.deepEqual(detail.searches.map(search => search.id), [original.id, changed.id]);
    assert.deepEqual(detail.criteria, original.criteria);
    const persisted = await (await context.request.get(api('/trips/' + originalBookmark.id))).json();
    assert.deepEqual(persisted, originalBookmark);

    if (mode === 'no-morning') {
      assert.deepEqual(changed.options, []);
      assert.ok(changed.warnings.some(warning => warning.code === 'REPLAN_NO_MATCH'));
      await page.getByText('Другого обратного рейса в выбранное местное время не найдено.').waitFor();
      await previous.getByText('Исходные варианты остаются доступны.').waitFor();
      assert.match(norm(await previous.getByTestId('previous-search-option').first().innerText()), /950,00 USD/u);
      await page.getByRole('link', { name: 'Предыдущий подбор' }).click();
      await page.waitForURL(origin + '/results/' + original.id);
      await page.getByTestId('search-option').nth(2).waitFor();
      assert.equal(await page.getByTestId('search-option').count(), 3);
      assert.deepEqual(errors, []);
      noOutside();
      console.log('T40 NO_MORNING_REPLACEMENT: passed');
      return;
    }

    assert.equal(changed.options.length, 1);
    const newOption = changed.options[0];
    assert.notEqual(newOption.id, pin.optionId);
    assert.equal(newOption.price.total.amount, 986);
    assert.equal(newOption.price.roundTrip.amount, 807);
    assert.deepEqual(newOption.price.stay, original.options[0].price.stay);
    assert.deepEqual(newOption.stay, original.options[0].stay);
    assert.deepEqual(newOption.outbound, original.options[0].outbound);
    assert.equal(newOption.inbound[0].number, 'PC 388');
    assert.match(norm(await page.getByTestId('search-option').first().innerText()), /986,00 USD/u);
    const newBookmark = await saveOption(page, newOption.title);
    assert.notEqual(newBookmark.id, originalBookmark.id);
    assert.equal(newBookmark.sourceOptionId, newOption.id);
    await page.getByText('Сохранено: 2', { exact: true }).waitFor();
    await page.goto(origin + '/profile');
    await page.getByRole('button', { name: 'Выйти', exact: true }).click();
    await page.waitForURL(origin + '/login');
    assert.equal((await context.request.get(api('/me'))).status(), 401);
    noOutside();

    const fresh = await browser.newContext({ viewport: { width: 390, height: 844 } });
    const noOutsideFresh = await localOnly(fresh, origin);
    const reopened = await fresh.newPage();
    reopened.setDefaultTimeout(10000);
    const reopenPosts = [];
    reopened.on('request', req => {
      if (req.method() === 'POST' && new URL(req.url()).pathname === '/api/v1/searches') reopenPosts.push(req);
    });
    await reopened.goto(origin + '/login');
    await reopened.getByLabel('Электронная почта').fill(account.email);
    await reopened.getByLabel('Пароль', { exact: true }).fill(account.password);
    await reopened.getByRole('button', { name: 'Войти', exact: true }).click();
    const trips = reopened.getByRole('list', { name: 'Сохранённые поездки' });
    await trips.getByRole('link', { name: originalTitle, exact: true }).click();
    const saved = reopened.getByRole('article', { name: 'Сохранённая поездка' });
    assert.match(norm(await saved.innerText()), /950,00 USD/u);
    await saved.getByRole('link', { name: 'Продолжить диалог' }).click();
    await reopened.getByText('Выбран вариант:', { exact: false }).waitFor();
    assert.equal(await reopened.locator('[data-chat-selected="true"]').getByRole('heading', { name: originalTitle }).count(), 1);
    await reopened.getByRole('list', { name: 'Переписка в этом диалоге' }).getByText(changeMessage, { exact: true }).first().waitFor();
    assert.equal(new URL(reopened.url()).hash, '#search-chat');
    await reopened.goto(origin + '/profile?conversation=' + original.conversationId);
    const profileConversation = reopened.getByTestId('profile-conversation');
    await profileConversation.getByText('986,00 USD', { exact: false }).waitFor();
    await profileConversation.getByRole('link', { name: 'Продолжить диалог' }).click();
    await reopened.waitForURL(origin + '/results/' + changed.id + '?conversation=' + original.conversationId + '#search-chat');
    await reopened.getByTestId('search-option').getByText('986,00 USD', { exact: false }).waitFor();
    await reopened.getByRole('list', { name: 'Переписка в этом диалоге' }).getByText(changeMessage, { exact: true }).first().waitFor();
    assert.equal(reopenPosts.length, 0);
    assert.equal((await (await fresh.request.get(api('/trips'))).json()).length, 2);
    assert.deepEqual(errors, []);
    noOutsideFresh();
    console.log('T40 F3-F4 986 USD: passed');
  } finally { await browser.close(); }
});

if (mode === 'available') test('T40 MANUAL_MODE: ручная форма в том же диалоге с явным подтверждением', {
  skip: !origin && 'Требуется Vite preview, HTTP API подменён только для этого сценария',
}, async () => {
  const browser = await chromium.launch(browserOptions);
  try {
    const page = await browser.newPage({ viewport: { width: 390, height: 844 } });
    page.setDefaultTimeout(8000);
    const conversationId = 'e35176fc-0008-429a-9fa9-8e4ab2f64d0e';
    const searchId = 'cf8b820a-b35b-430f-ae14-0e81bab07514';
    const ts = '2026-12-20T12:00:00Z';
    const searchPosts = [];
    const criteria = { originCityId: 'RU:PEE', destinationCityId: 'VN:DAD', outboundDate: '2027-06-10',
      returnDate: '2027-06-17', adults: 1, budget: { amount: 1200, currency: 'USD' }, stayTypes: ['HOTEL', 'APARTMENT'] };
    const user = { id: 'b96a994d-3b8a-40d3-9ee3-ba7ec943c96b', sequence: 1, role: 'USER',
      text: 'Хочу продолжить поездку', createdAt: ts };
    const assistant = { id: '5b9ff6f5-133a-472a-8c9c-242912b68881', sequence: 2,
      role: 'ASSISTANT', text: 'Модель недоступна. Можно продолжить вручную.', createdAt: ts };
    await page.route('**/api/v1/**', route => {
      const req = route.request();
      const path = new URL(req.url()).pathname;
      if (path === '/api/v1/places/cities') return route.fulfill({ status: 200, json: { cities: [
        { id: 'RU:MOW', name: 'Москва', countryCode: 'RU' },
        { id: 'TR:IST', name: 'Стамбул', countryCode: 'TR' },
        { id: 'TR:AYT', name: 'Анталья', countryCode: 'TR' },
        { id: 'RU:PEE', name: 'Пермь', countryCode: 'RU' },
        { id: 'VN:DAD', name: 'Дананг', countryCode: 'VN' },
      ] } });
      if (path === '/api/v1/me') return route.fulfill({ status: 401,
        headers: { 'X-CSRF-Token': 'local-t40' }, json: { code: 'AUTH_REQUIRED', message: 'Гость' } });
      if (path === '/api/v1/conversations/' + conversationId) return route.fulfill({ status: 200,
        json: { summary: { id: conversationId, title: 'Диалог', createdAt: ts }, messages: [], searches: [] } });
      if (path === '/api/v1/conversations/' + conversationId + '/messages') return route.fulfill({
        status: 201, json: { action: 'MANUAL_MODE', userMessage: user, assistantMessage: assistant } });
      if (path === '/api/v1/searches' && req.method() === 'POST') {
        searchPosts.push(req.postDataJSON());
        return route.fulfill({ status: 202, json: { id: searchId, conversationId,
          status: 'PENDING', statusUrl: '/api/v1/searches/' + searchId } });
      }
      if (path === '/api/v1/searches/' + searchId) return route.fulfill({ status: 200,
        json: { id: searchId, conversationId, status: 'COMPLETED', criteria, options: [], warnings: [], createdAt: ts, checkedAt: ts } });
      return route.fulfill({ status: 404, json: { code: 'NOT_FOUND', message: 'Неожиданный маршрут' } });
    });
    await page.goto(origin + '/results?conversation=' + conversationId + '#search-chat');
    await sendMessage(page, conversationId, user.text);
    const manual = page.getByRole('region', { name: 'Ручная форма' });
    await manual.getByRole('combobox', { name: 'Город отправления' }).selectOption(criteria.originCityId);
    await manual.getByRole('combobox', { name: 'Город назначения' }).selectOption(criteria.destinationCityId);
    assert.equal(await manual.getByRole('combobox', { name: 'Город отправления' }).locator('option:checked').innerText(), 'Пермь');
    assert.equal(await manual.getByRole('combobox', { name: 'Город назначения' }).locator('option:checked').innerText(), 'Дананг');
    await manual.getByLabel('Взрослые').fill('1');
    await manual.getByLabel('Дата вылета').fill(criteria.outboundDate);
    await manual.getByLabel('Дата возвращения').fill(criteria.returnDate);
    await manual.getByLabel('Общий бюджет').fill('1200');
    await manual.getByRole('combobox', { name: 'Валюта', exact: true }).selectOption('USD');
    await manual.getByRole('button', { name: 'Проверить ручные условия' }).click();
    await page.getByText('Ручной подбор: Пермь → Дананг.', { exact: false }).waitFor();
    assert.equal(searchPosts.length, 0);
    await page.getByRole('button', { name: 'Запустить ручной подбор' }).click();
    await page.waitForURL(origin + '/results/' + searchId);
    assert.deepEqual(searchPosts, [{ mode: 'SEARCH', conversationId, criteria }]);
    console.log('T40 MANUAL_MODE: passed');
  } finally { await browser.close(); }
});
