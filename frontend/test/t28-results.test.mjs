import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import test from 'node:test';
import { chromium } from 'playwright-core';
import { localOnly } from './support/acceptance-browser.mjs';

const origin = process.env.TRIPMIND_TEST_URL;
const api = path => origin + '/api/v1' + path;
const browserOptions = process.env.TRIPMIND_CHROME_PATH
  ? { executablePath: process.env.TRIPMIND_CHROME_PATH } : { channel: 'chrome' };
const normalize = value => value.replace(/\s+/gu, ' ').trim();

async function register(context) {
  const me = await context.request.get(api('/me'));
  assert.equal(me.status(), 401);
  const token = me.headers()['x-csrf-token'];
  assert.ok(token);
  const reg = await context.request.post(api('/auth/register'), {
    headers: { 'X-CSRF-Token': token },
    data: { email: 't28-' + randomUUID() + '@example.test', password: 'local-e2e-t28-password' },
  });
  assert.equal(reg.status(), 201, await reg.text());
}

async function searchByAction(page, button) {
  const accepted = page.waitForResponse(resp =>
    new URL(resp.url()).pathname === '/api/v1/searches' && resp.request().method() === 'POST');
  await button.click();
  const resp = await accepted;
  assert.equal(resp.status(), 202, await resp.text());
  const data = await resp.json();
  assert.ok(resp.request().headers()['idempotency-key']);
  await page.waitForURL(origin + '/results/' + data.id);
  await page.getByText('Подбор завершён', { exact: true }).waitFor();
  const outcome = await page.request.get(api('/searches/' + data.id));
  assert.equal(outcome.status(), 200);
  return { data: await outcome.json(), body: resp.request().postDataJSON() };
}

async function clarify(page, text) {
  const response = page.waitForResponse(resp => resp.request().method() === 'POST' &&
    /^\/api\/v1\/conversations\/[^/]+\/messages$/.test(new URL(resp.url()).pathname));
  await page.getByRole('textbox', { name: 'Ваше уточнение' }).fill(text);
  await page.getByRole('button', { name: 'Отправить уточнение' }).click();
  const reply = await response;
  assert.equal(reply.status(), 201, await reply.text());
  assert.deepEqual(reply.request().postDataJSON(), { text }, 'Уточнение уходит обычной репликой');
  return reply.json();
}

test('T28: реальный Spring/PostgreSQL — бюджет, другой город, фокус и независимое обновление цены',
  { skip: !origin && 'Запустите Vite preview и Spring test с временной PostgreSQL' }, async () => {
    const browser = await chromium.launch(browserOptions);
    try {
      const context = await browser.newContext({ viewport: { width: 390, height: 844 } });
      const noExternalRequests = await localOnly(context, origin);
      await register(context);
      const page = await context.newPage();
      page.setDefaultTimeout(9000);
      const sends = [];
      page.on('request', req => {
        if (new URL(req.url()).pathname === '/api/v1/searches' && req.method() === 'POST') sends.push(req.postDataJSON());
      });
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
      const confirmed = () => page.getByRole('button', { name: 'Подтвердить и запустить подбор' });
      const original = (await searchByAction(page, confirmed())).data;
      const cards = page.getByTestId('search-option');
      await cards.nth(2).waitFor();
      assert.deepEqual(await cards.locator('.option-price').allTextContents().then(items => items.map(normalize)),
        ['950,00 USD', '1 088,00 USD', '1 134,90 USD']);
      assert.equal(await page.getByText('Проверка завершена:', { exact: false }).count(), 0);
      assert.equal(await page.getByText('Подбор завершён', { exact: true }).count(), 1);
      assert.equal(await cards.nth(1).getByText('Цена проверена:', { exact: false }).locator('time').getAttribute('datetime'),
        original.options[1].checkedAt);

      const optionId = original.options[1].id;
      const cardAnchor = 'search-option-' + optionId;
      await page.goto(origin + '/results/' + original.id + '#' + cardAnchor);
      await cards.nth(2).waitFor();
      await page.waitForFunction(id => document.activeElement.id === id, cardAnchor);
      assert.equal(await page.evaluate(() => document.documentElement.scrollWidth > innerWidth), false);

      const save = page.waitForResponse(response => response.request().method() === 'POST' &&
        new URL(response.url()).pathname === '/api/v1/trips');
      await cards.nth(1).getByRole('button', { name: 'Сохранить: Дневное возвращение' }).click();
      const saved = await save;
      assert.equal(saved.status(), 201, await saved.text());
      const trip = await saved.json();
      assert.equal(trip.sourceOptionId, optionId);
      const snapshot = await (await context.request.get(api('/trips/' + trip.id))).json();

      assert.equal(await page.getByText('Изменить город или бюджет', { exact: true }).count(), 0);
      const oldPostCount = sends.length;
      await clarify(page, 'Бюджет 949,99 USD');
      await confirmed().waitFor();
      assert.equal(sends.length, oldPostCount);
      assert.equal(await cards.count(), 3, 'Предыдущие карточки остаются до явного подтверждения');
      const cheaper = await searchByAction(page, confirmed());
      assert.equal(cheaper.data.conversationId, original.conversationId);
      assert.notEqual(cheaper.data.id, original.id);
      assert.deepEqual(cheaper.data.criteria.budget, { amount: 949.99, currency: 'USD' });
      assert.deepEqual(cheaper.data.options, []);
      assert.deepEqual(cheaper.data.nearestTotal, { amount: 950, currency: 'USD' });
      assert.equal(normalize(await page.getByText(/Ближайшая сумма/).innerText()), 'Ближайшая сумма: 950,00 USD.');
      await page.getByRole('link', { name: 'Предыдущий подбор' }).waitFor();

      await clarify(page, 'Хочу в Анталью, бюджет 1200 USD');
      const another = await searchByAction(page, confirmed());
      assert.equal(another.data.conversationId, original.conversationId);
      assert.equal(another.data.criteria.destinationCityId, 'TR:AYT');
      assert.equal(another.data.criteria.originCityId, original.criteria.originCityId);
      assert.equal(another.data.criteria.outboundDate, original.criteria.outboundDate);
      assert.equal(another.data.criteria.returnDate, original.criteria.returnDate);
      assert.equal(another.data.criteria.adults, original.criteria.adults);
      assert.deepEqual([...another.data.criteria.stayTypes].sort(), [...original.criteria.stayTypes].sort());
      await page.locator('main .subtitle').filter({ hasText: 'Москва → Анталья' }).waitFor();
      assert.equal(await page.getByTestId('search-option').count(), 0);
      // Старые реплики видимы в чате, но в новой выдаче не должно быть карточек предыдущего города.
      assert.equal(await page.getByRole('region', { name: 'Предыдущие результаты' }).count(), 0);
      assert.doesNotMatch(await page.locator('main .subtitle').first().innerText(), /Стамбул|PC 387|Istanbul Center|Seyithan/u);

      await page.goto(origin + '/profile?trip=' + trip.id);
      await page.getByText('Кнопка запустит новый подбор.', { exact: false }).waitFor();
      const fresh = await searchByAction(page, page.getByRole('button', { name: 'Обновить цены', exact: true }));
      assert.deepEqual(fresh.body, { mode: 'REFRESH_PRICES', savedTripId: trip.id });
      assert.equal(fresh.data.sourceTripId, trip.id);
      assert.notEqual(fresh.data.id, original.id);
      assert.equal(fresh.data.conversationId, original.conversationId);
      assert.deepEqual(fresh.data.criteria, snapshot.criteria);
      await page.getByText('Это новый подбор по условиям закладки.', { exact: false }).waitFor();
      const after = await context.request.get(api('/trips/' + trip.id));
      assert.equal(after.status(), 200);
      assert.deepEqual(await after.json(), snapshot);
      await page.getByRole('link', { name: 'К исходной закладке' }).click();
      const savedTrip = page.getByRole('article', { name: 'Сохранённая поездка' });
      await savedTrip.getByRole('heading', { name: 'Дневное возвращение' }).waitFor();
      assert.match(normalize(await savedTrip.innerText()), /1 088,00 USD/u);
      noExternalRequests();
    } finally { await browser.close(); }
  });
