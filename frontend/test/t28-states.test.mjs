import assert from 'node:assert/strict';
import test from 'node:test';
import { chromium } from 'playwright-core';

const origin = process.env.TRIPMIND_TEST_URL ?? 'http://127.0.0.1:4173';
const id = 'b96a994d-3b8a-40d3-9ee3-ba7ec943c96b';
const newId = 'cf8b820a-b35b-430f-ae14-0e81bab07514';
const conv = 'e35176fc-0008-429a-9fa9-8e4ab2f64d0e';
const flightId = 'fa75f8f1-a21e-4fd3-911e-0bf3f116b6f3';
const stayId = '5b9ff6f5-133a-472a-8c9c-242912b68881';
const stamp = '2026-12-20T12:00:00Z';
const criteria = {
  originCityId: 'RU:MOW', destinationCityId: 'TR:AYT', outboundDate: '2027-06-10', returnDate: '2027-06-17',
  adults: 2, budget: { amount: 85000, currency: 'RUB' }, stayTypes: ['HOTEL', 'APARTMENT'],
};
const flight = {
  number: 'TK 28', from: 'VKO', to: 'AYT', departure: '2027-06-10T04:00:00', arrival: '2027-06-10T08:35:00',
  departureTimeZone: 'Europe/Moscow', arrivalTimeZone: 'Europe/Istanbul',
};

function outcome(status, searchId) {
  const warnings = status === 'FAILED'
    ? [{ code: 'SOURCE_TIMEOUT', source: 'FLIGHTS', message: 'Поставщик не ответил.' }]
    : [{ code: 'EXCHANGE_RATE_UNAVAILABLE', source: 'EXCHANGE', message: 'Курс недоступен.' }];
  const options = status === 'PARTIAL' ? [
    {
      id: flightId, title: 'Только перелёт в Анталью', outbound: [flight], checkedAt: stamp,
      price: { status: 'PARTIAL', originalRoundTrip: { amount: 771, currency: 'USD' }, exchangeRates: [] },
    },
    {
      id: stayId, title: 'Только жильё', checkedAt: stamp,
      stay: { type: 'HOTEL', name: 'Локальный отель Антальи', source: 'Google Hotels',
        checkIn: '2027-06-10', checkOut: '2027-06-17', nights: 7 },
      price: { status: 'PARTIAL', stay: { amount: 16110, currency: 'RUB' }, exchangeRates: [] },
    },
  ] : [];
  return { id: searchId, conversationId: conv, criteria, status, warnings, options, createdAt: stamp, checkedAt: stamp };
}
const norm = text => text.replace(/\s+/gu, ' ').trim();

async function mock(page, status, requests) {
  await page.route('**/api/v1/**', route => {
    const req = route.request();
    const path = new URL(req.url()).pathname;
    if (path === '/api/v1/me') return route.fulfill({
      status: 401, json: { code: 'AUTH_REQUIRED', message: 'Гость' }, headers: { 'X-CSRF-Token': 't28-local' },
    });
    if (path === '/api/v1/searches/' + id) return route.fulfill({ status: 200, json: outcome(status, id) });
    if (path === '/api/v1/searches/' + newId) return route.fulfill({ status: 200, json: outcome('PARTIAL', newId) });
    if (path === '/api/v1/searches' && req.method() === 'POST') {
      requests.push({ body: req.postDataJSON(), idempotencyKey: req.headers()['idempotency-key'] });
      return route.fulfill({ status: 202, json: { id: newId, conversationId: conv, status: 'PENDING',
        statusUrl: '/api/v1/searches/' + newId } });
    }
    return route.fulfill({ status: 404, json: { code: 'NOT_FOUND', message: 'Нет записи' } });
  });
}

test('T28 controlled: частичные составляющие, отдельная валюта, ошибки и фокус карточки', async t => {
  const browser = await chromium.launch(process.env.TRIPMIND_CHROME_PATH
    ? { executablePath: process.env.TRIPMIND_CHROME_PATH } : { channel: 'chrome' });
  try {
    await t.test('flight-only и stay-only сохраняют подтверждённую часть, но не выдумывают итог', async () => {
      const page = await browser.newPage({ viewport: { width: 390, height: 844 } });
      try {
        await mock(page, 'PARTIAL', []);
        await page.goto(origin + '/results/' + id + '#search-option-' + stayId);
        const cards = page.getByTestId('search-option');
        await cards.nth(1).waitFor();
        await page.waitForFunction(target => document.activeElement.id === target, 'search-option-' + stayId);
        assert.equal(await page.getByText('Подбор завершён с неполными данными').count(), 1);
        assert.equal(await page.getByText('Курс недоступен.', { exact: true }).count(), 1);
        assert.equal(await page.getByText('Итог не подтверждён', { exact: true }).count(), 2);
        assert.deepEqual((await cards.nth(0).locator('dd').allTextContents()).map(norm),
          ['771,00 USD (исходная валюта)', 'Нет полной цены']);
        assert.deepEqual((await cards.nth(1).locator('dd').allTextContents()).map(norm),
          ['Нет полной цены', '16 110,00 RUB']);
        assert.equal(await cards.nth(0).getByRole('region', { name: 'Жильё' }).count(), 0);
        assert.match(await cards.nth(0).innerText(), /VKO → AYT/u);
        assert.equal(await page.getByText(/Стамбул|Seyithan|Istanbul Center|SAW/).count(), 0);
        assert.equal(await page.getByText('Проверка завершена:', { exact: false }).count(), 0);
        for (const card of await cards.all()) {
          assert.equal(await card.getByText('Цена проверена:', { exact: false }).locator('time').getAttribute('datetime'), stamp);
        }
      } finally { await page.close(); }
    });

    await t.test('ошибка сохраняет предупреждение и доступный явный повтор', async () => {
      const page = await browser.newPage();
      const requests = [];
      try {
        await mock(page, 'FAILED', requests);
        await page.goto(origin + '/results/' + id);
        await page.getByText('Не удалось завершить подбор', { exact: true }).waitFor();
        await page.getByText('Поставщик не ответил.', { exact: true }).waitFor();
        assert.equal(await page.getByTestId('search-option').count(), 0);
        assert.equal(requests.length, 0);
        await page.getByRole('button', { name: 'Повторить подбор', exact: true }).click();
        await page.waitForURL(origin + '/results/' + newId);
        assert.deepEqual(requests.map(req => req.body), [{ mode: 'SEARCH', conversationId: conv, criteria }]);
        assert.match(requests[0].idempotencyKey, /^[0-9a-f-]{36}$/);
      } finally { await page.close(); }
    });
  } finally { await browser.close(); }
});
