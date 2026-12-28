import assert from 'node:assert/strict';
import test from 'node:test';
import { chromium } from 'playwright-core';
import { localOnly } from './support/acceptance-browser.mjs';

const origin = process.env.TRIPMIND_TEST_URL ?? 'http://127.0.0.1:4173';
const tripId = 'd6c59477-7fd6-47f3-86b1-b9a076e422cf';
const searchId = 'b96a994d-3b8a-40d3-9ee3-ba7ec943c96b';
const optionId = 'fa75f8f1-a21e-4fd3-911e-0bf3f116b6f3';
const conversationId = 'e35176fc-0008-429a-9fa9-8e4ab2f64d0e';
const savedAt = '2026-12-22T12:30:00Z';
const checkedAt = '2026-12-22T12:20:00Z';
const criteria = { originCityId: 'RU:LED', destinationCityId: 'RU:KGD',
  outboundDate: '2027-01-03', returnDate: '2027-01-08', adults: 1,
  budget: { amount: 65000, currency: 'RUB' }, stayTypes: ['HOTEL'] };
const firstLeg = { number: 'SU 601', from: 'LED', to: 'SVO', departure: '2027-01-03T09:20:00',
  arrival: '2027-01-03T10:55:00', departureTimeZone: 'Europe/Moscow', arrivalTimeZone: 'Europe/Moscow' };
const transfer = { number: 'SU 1008', from: 'SVO', to: 'KGD', departure: '2027-01-03T13:05:00',
  arrival: '2027-01-03T14:20:00', departureTimeZone: 'Europe/Moscow', arrivalTimeZone: 'Europe/Kaliningrad' };
const inbound = { number: 'DP 601', from: 'KGD', to: 'LED', departure: '2027-01-08T20:10:00',
  arrival: '2027-01-08T22:55:00', departureTimeZone: 'Europe/Kaliningrad', arrivalTimeZone: 'Europe/Moscow' };
const stops = ['Музей Мирового океана', 'Кафедральный собор', 'Остров Канта', 'Рыбная деревня',
  'Фридландские ворота', 'Калининградский областной историко-художественный музей', 'Парк Южный'];
const money = amount => ({ amount, currency: 'RUB' });
const trip = { id: tripId, conversationId, sourceSearchId: searchId, sourceOptionId: optionId,
  conversationUrl: '/results/' + searchId, criteria, savedAt,
  option: { id: optionId, title: 'SU 601 / DP 601 · Длинное название гостиницы в центре Калининграда',
    checkedAt, outbound: [firstLeg, transfer], inbound: [inbound],
    price: { status: 'COMPLETE', total: money(41250), roundTrip: money(18600), stay: money(22650) },
    stay: { type: 'HOTEL', name: 'Длинное название гостиницы в центре Калининграда',
      source: 'Google Hotels', rating: '4.6', checkIn: '2027-01-03', checkOut: '2027-01-08', nights: 5 } },
  walk: { distanceMeters: 2291, walkingSeconds: 2280, stops: stops.map(name => ({ name })) },
};
const partial = { ...trip, option: { ...trip.option, inbound: undefined, stay: undefined,
  price: { status: 'PARTIAL', originalRoundTrip: { amount: 771, currency: 'USD' } } }, walk: { stops: [] } };
const resultHref = '/results/' + searchId + '?trip=' + tripId;
const norm = str => str.replace(/\s+/gu, ' ').trim();

test('сохранённая поездка: визуальная иерархия, маршруты, частичный снимок и действия', async t => {
  const browser = await chromium.launch(process.env.TRIPMIND_CHROME_PATH
    ? { executablePath: process.env.TRIPMIND_CHROME_PATH } : { channel: 'chrome' });
  try {
    for (const width of [1360, 1024, 390, 320]) await t.test(width + ' px', async () => {
      const context = await browser.newContext({ viewport: { width, height: 900 } });
      const noExternalRequests = await localOnly(context, origin);
      try {
        const page = await context.newPage();
        const writes = [];
        let response = trip;
        await page.route('**/api/v1/**', route => {
          const req = route.request(), path = new URL(req.url()).pathname;
          if (req.method() !== 'GET') writes.push(path);
          if (path === '/api/v1/me') return route.fulfill({ json: { id: 'layout-example', email: 'layout@example.test' },
            headers: { 'X-CSRF-Token': 'saved-trip-layout' } });
          if (path === '/api/v1/places/cities') return route.fulfill({ json: { cities: [] } });
          if (path === '/api/v1/trips/' + tripId) return route.fulfill({ json: response });
          return route.fulfill({ status: 404, json: { code: 'NOT_FOUND', message: 'Нет записи' } });
        });
        await page.goto(origin + '/profile?trip=' + tripId);
        const card = page.getByRole('article', { name: 'Сохранённая поездка' });
        await card.getByRole('heading', { name: trip.option.title, exact: true }).waitFor();
        assert.equal(await card.locator('.saved-trip-route').innerText(), 'LED → KGD');
        assert.match(norm(await card.locator('.saved-trip-summary').innerText()), /Взрослых: 1/u);
        const price = card.getByRole('region', { name: 'Стоимость поездки' });
        assert.equal(norm(await price.locator('.saved-price-total dd').innerText()), '41 250,00 RUB');
        assert.equal(await price.locator('.saved-price-meta time').nth(0).getAttribute('datetime'), savedAt);
        assert.equal(await price.locator('.saved-price-meta time').nth(1).getAttribute('datetime'), checkedAt);
        assert.equal(await price.getByText('Цены могут измениться.', { exact: true }).count(), 1);
        assert.equal(await price.locator('.saved-price-total dd').evaluate(el => getComputedStyle(el).color), 'rgb(0, 94, 88)');
        const flight = card.getByRole('region', { name: 'Перелёт туда' });
        assert.equal(await flight.locator('.saved-flight-segments li').count(), 2);
        assert.deepEqual(await flight.locator('time strong').allTextContents(), ['09:20', '10:55', '13:05', '14:20']);
        assert.deepEqual(await flight.locator('time').evaluateAll(els => els.map(el => el.getAttribute('datetime'))),
          [firstLeg.departure, firstLeg.arrival, transfer.departure, transfer.arrival]);
        assert.equal(await card.getByText('Даты и время местные для каждого аэропорта.', { exact: true }).count(), 1);
        const housing = card.getByRole('region', { name: 'Жильё' });
        assert.equal(await housing.getByText('Рейтинг: 4.6', { exact: true }).count(), 1);
        const walk = card.getByRole('region', { name: 'Прогулка' });
        assert.deepEqual(await walk.locator('.saved-walk-stops li > span:last-child').allTextContents(), stops);
        assert.deepEqual(await walk.locator('.saved-walk-number').allTextContents(), stops.map((_, i) => String(i + 1)));
        assert.equal(await walk.getByRole('link', { name: 'Открыть сохранённую прогулку' }).getAttribute('href'),
          '/walk/' + searchId + '/' + optionId + '?trip=' + tripId);
        assert.equal(await card.getByRole('link', { name: 'Открыть исходный подбор' }).getAttribute('href'), resultHref);
        assert.equal(await card.getByRole('link', { name: 'Продолжить диалог' }).getAttribute('href'), resultHref + '#search-chat');
        assert.equal(await card.getByRole('button', { name: 'Обновить цены' }).count(), 1);
        const boxes = await card.evaluate(el => {
          const b = node => { const r = node.getBoundingClientRect(); return { x: r.x, y: r.y, width: r.width,
            height: r.height, right: r.right, bottom: r.bottom, scroll: node.scrollWidth, client: node.clientWidth }; };
          return { card: b(el), flights: Array.from(el.querySelectorAll('.saved-flight-leg')).map(b),
            sections: Array.from(el.querySelectorAll(':scope > section, .saved-price-overview, .saved-flight-times, .saved-walk-stops, .saved-trip-controls .button')).map(b) };
        });
        if (width > 580) {
          assert.ok(boxes.card.width > 700, 'Десктоп использует доступную ширину');
          assert.ok(Math.abs(boxes.flights[0].y - boxes.flights[1].y) < 1);
          assert.ok(Math.abs(boxes.flights[0].height - boxes.flights[1].height) < 1);
        } else {
          assert.ok(boxes.flights[0].bottom < boxes.flights[1].y, 'На телефоне направления идут друг за другом');
        }
        for (const box of boxes.sections) {
          assert.ok(box.x >= boxes.card.x && box.right <= boxes.card.right + 1);
          assert.ok(box.scroll <= box.client + 1, width + 'px: переполнение секции');
        }
        assert.equal(await page.evaluate(() => document.documentElement.scrollWidth > innerWidth), false);
        if (process.env.TRIPMIND_SAVED_TRIP_SCREENSHOT && [1360, 320].includes(width))
          await card.screenshot({ path: process.env.TRIPMIND_SAVED_TRIP_SCREENSHOT + '-' + width + '.png' });
        if (width === 320) {
          response = partial;
          await page.reload();
          await card.getByText('Итог не подтверждён', { exact: true }).waitFor();
          assert.equal(await card.getByText('771,00 USD (исходная валюта)', { exact: false }).count(), 1);
          assert.equal(await card.getByRole('region', { name: 'Перелёт обратно' }).getByText('Данных о рейсе нет.', { exact: true }).count(), 1);
          assert.equal(await card.getByRole('region', { name: 'Жильё' }).getByText('Данных о жилье нет.', { exact: true }).count(), 1);
          assert.equal(await card.getByText('В сохранённой прогулке нет остановок.', { exact: true }).count(), 1);
          assert.equal(await page.evaluate(() => document.documentElement.scrollWidth > innerWidth), false);
        }
        await card.getByRole('button', { name: 'Удалить поездку' }).click();
        await card.getByRole('button', { name: 'Отмена' }).click();
        assert.equal(await card.getByRole('button', { name: 'Удалить из сохранённых' }).count(), 0);
        assert.deepEqual(writes, [], 'Чтение снимка и отмена удаления не отправляют записей или поиска');
        noExternalRequests();
        console.log(width + ' px: saved card ' + boxes.card.width.toFixed(0) + ' px; safe columns and actions');
      } finally { await context.close(); }
    });
  } finally { await browser.close(); }
});
