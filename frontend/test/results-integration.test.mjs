import assert from 'node:assert/strict';
import test from 'node:test';
import { chromium } from 'playwright-core';
import { localOnly, screenshot } from './support/acceptance-browser.mjs';

const origin = process.env.TRIPMIND_TEST_URL;
const browserOptions = process.env.TRIPMIND_CHROME_PATH
  ? { executablePath: process.env.TRIPMIND_CHROME_PATH } : { channel: 'chrome' };

function normalize(value) { return value.replace(/\s+/gu, ' ').trim(); }

async function proposal(page, budget) {
  await page.goto(origin);
  const region = page.getByRole('region', { name: 'Параметры поездки' });
  await region.getByRole('textbox', { name: 'Описание поездки' }).fill('Из Москвы в Стамбул');
  await region.getByRole('button', { name: 'Указать вручную' }).click();
  await region.getByLabel('Взрослые').fill('2');
  await region.getByLabel('Заезд', { exact: true }).fill('2027-06-10');
  await region.getByLabel('Выезд', { exact: true }).fill('2027-06-17');
  await region.getByRole('spinbutton', { name: 'Общий бюджет' }).fill(budget);
  await region.getByRole('combobox', { name: 'Валюта' }).selectOption('USD');
  await region.getByRole('button', { name: 'Сохранить', exact: true }).click();
  const button = region.getByRole('button', { name: 'Подтвердить и запустить подбор' });
  await button.waitFor();
  return button;
}

async function confirm(page, button) {
  const started = page.waitForResponse(res => new URL(res.url()).pathname === '/api/v1/searches' && res.request().method() === 'POST');
  await button.click();
  const res = await started;
  assert.equal(res.status(), 202, await res.text());
  const accepted = await res.json();
  assert.equal(res.headers()['location'], accepted.statusUrl);
  assert.ok(res.request().headers()['idempotency-key']);
  await page.waitForURL(origin + '/results/' + accepted.id);
  return accepted;
}

test('реальная выдача A и пустая выдача с уточнением, без моков HTTP',
  { skip: !origin && 'Запустите Spring test с временной PostgreSQL и Vite preview' }, async t => {
    const browser = await chromium.launch(browserOptions);
    try {
      await t.test('A: три карточки, суммы, жильё, рейсы, местные даты и источники', async () => {
        const ctx = await browser.newContext({ viewport: { width: 1360, height: 900 } });
        const noExternalRequests = await localOnly(ctx, origin);
        try {
          const page = await ctx.newPage();
          page.setDefaultTimeout(8000);
          const starts = [];
          page.on('request', req => {
            if (new URL(req.url()).pathname === '/api/v1/searches' && req.method() === 'POST') starts.push(req);
          });
          const button = await proposal(page, '1200');
          assert.equal(starts.length, 0, 'Поиск не должен начаться до явного подтверждения');
          const accepted = await confirm(page, button);
          const cards = page.getByTestId('search-option');
          await cards.nth(2).waitFor();
          assert.equal(await cards.count(), 3);
          assert.deepEqual((await cards.locator('.option-price').allTextContents()).map(normalize),
            ['950,00 USD', '1 088,00 USD', '1 134,90 USD']);
          assert.deepEqual((await cards.nth(0).locator('dd').allTextContents()).map(normalize), ['771,00 USD', '179,00 USD']);
          assert.deepEqual((await cards.nth(1).locator('dd').allTextContents()).map(normalize), ['807,00 USD', '281,00 USD']);
          assert.deepEqual((await cards.nth(2).locator('dd').allTextContents()).map(normalize), ['771,00 USD', '363,90 USD']);
          for (const [index, name, app] of [[0, 'Seyithan Palace Hotel', 'Google Hotels'],
              [1, 'ibis Istanbul Esenyurt', 'Google Hotels'], [2, 'Istanbul Center', 'Airbnb']]) {
            const content = normalize(await cards.nth(index).innerText());
            assert.match(content, new RegExp(name));
            assert.match(content, new RegExp(app));
            assert.match(content, /PC 387.*04:00.*08:10/u);
            assert.match(content, /Рейтинг:/u);
          }
          assert.equal(await page.getByText('Прилёт на следующий день', { exact: true }).count(), 2);
          const low = normalize(await cards.nth(0).innerText());
          assert.match(low, /PC 386.*17 июня 2027 г\., 22:40.*18 июня 2027 г\., 02:55/u);
          const actual = await ctx.request.get(origin + accepted.statusUrl);
          assert.equal(actual.status(), 200);
          const json = await actual.json();
          assert.equal(json.status, 'COMPLETED');
          assert.deepEqual(json.options.map(x => x.price.total.amount), [950, 1088, 1134.9]);
          assert.match(low, /Google Flights/u);
          assert.deepEqual(json.options[0].sources, ['Google Flights', 'Google Hotels']);
          assert.equal(starts.length, 1);
          await screenshot(page, 'comparison.png');
          noExternalRequests();
        } finally { await ctx.close(); }
      });
      await t.test('949,99 USD: ноль карточек, ближайшая цена и вопрос в том же разговоре', async () => {
        const ctx = await browser.newContext({ viewport: { width: 390, height: 844 } });
        const noExternalRequests = await localOnly(ctx, origin);
        try {
          const page = await ctx.newPage();
          page.setDefaultTimeout(8000);
          const accepted = await confirm(page, await proposal(page, '949.99'));
          await page.getByText('Подходящих вариантов нет.', { exact: true }).waitFor();
          assert.equal(await page.getByTestId('search-option').count(), 0);
          assert.equal(normalize(await page.getByText(/Ближайшая сумма/).innerText()), 'Ближайшая сумма: 950,00 USD.');
          assert.equal(await page.evaluate(() => document.documentElement.scrollWidth > innerWidth), false);
          const chat = page.getByRole('region', { name: 'Уточнить поездку' });
          await chat.getByRole('textbox', { name: 'Ваше уточнение' }).fill('А если на день позже?');
          const receive = page.waitForResponse(res =>
            new URL(res.url()).pathname === '/api/v1/conversations/' + accepted.conversationId + '/messages');
          await chat.getByRole('button', { name: 'Отправить уточнение' }).click();
          const reply = await receive;
          assert.equal(reply.status(), 201);
          assert.equal((await reply.json()).action, 'CLARIFY');
          await chat.getByText('На день позже вылет туда, обратный вылет или обе даты?', { exact: true }).waitFor();
          const history = await ctx.request.get(origin + '/api/v1/conversations/' + accepted.conversationId);
          assert.equal(history.status(), 200);
          assert.equal((await history.json()).messages.length, 4);
          noExternalRequests();
        } finally { await ctx.close(); }
      });
    } finally { await browser.close(); }
  });
