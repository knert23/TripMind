import assert from 'node:assert/strict';
import test from 'node:test';
import { chromium } from 'playwright-core';
import { localOnly } from './support/acceptance-browser.mjs';

const origin = process.env.TRIPMIND_TEST_URL ?? 'http://127.0.0.1:4173';
const searchId = 'b96a994d-3b8a-40d3-9ee3-ba7ec943c96b';
const conversationId = 'e35176fc-0008-429a-9fa9-8e4ab2f64d0e';
const tripId = 'd6c59477-7fd6-47f3-86b1-b9a076e422cf';
const stamp = '2026-12-20T12:00:00Z';
const criteria = {
  originCityId: 'RU:MOW', destinationCityId: 'TR:IST', outboundDate: '2027-06-10', returnDate: '2027-06-17',
  adults: 2, budget: { amount: 150000, currency: 'RUB' }, stayTypes: ['HOTEL', 'APARTMENT'],
};
const flight = {
  number: 'TK 28', from: 'VKO', to: 'IST', departure: '2027-06-10T04:00:00', arrival: '2027-06-10T08:35:00',
  departureTimeZone: 'Europe/Moscow', arrivalTimeZone: 'Europe/Istanbul',
};
const transfer = { ...flight, number: 'TK 2892', from: 'IST', to: 'SAW', departure: '2027-06-10T14:10:00', arrival: '2027-06-11T03:00:00' };
const back = { ...flight, number: 'TK 31', from: 'IST', to: 'VKO', departure: '2027-06-17T10:00:00', arrival: '2027-06-17T14:00:00' };
const stay = { type: 'HOTEL', name: 'Небольшой отель', source: 'Google Hotels', checkIn: '2027-06-10',
  checkOut: '2027-06-17', nights: 7, rating: '4.8' };
const ids = ['fa75f8f1-a21e-4fd3-911e-0bf3f116b6f3', '5b9ff6f5-133a-472a-8c9c-242912b68881', 'de370897-cc1d-494a-8a0f-2708e8160688'];
const money = amount => ({ amount, currency: 'RUB' });
const options = [
  { id: ids[0], title: 'Удобный семейный вариант с долгой пересадкой и поздним возвращением', checkedAt: stamp,
    outbound: [flight, transfer], inbound: [back], stay: { ...stay, name: 'Отель рядом с набережной и историческим центром, семейный номер' },
    sources: ['Search API', 'Google Flights', 'Geoapify'], reason: 'Удобнее вернуться: сравнили местное время прилёта, пересадки и длительность.',
    price: { status: 'COMPLETE', total: money(129900), roundTrip: money(89900), stay: money(40000) } },
  { id: ids[1], title: 'Эконом', checkedAt: stamp, outbound: [flight], inbound: [back], stay, sources: ['SearchAPI'], reason: 'Самая низкая подтверждённая цена среди подходящих вариантов.',
    price: { status: 'COMPLETE', total: money(95000), roundTrip: money(65000), stay: money(30000) } },
  { id: ids[2], title: 'Больше вариантов для ночёвки', checkedAt: stamp, inbound: [back, transfer], sources: [],
    reason: 'Проверьте цену: подтверждённой общей суммы в валюте бюджета нет.',
    price: { status: 'PARTIAL', originalRoundTrip: { amount: 771, currency: 'USD' } } },
];
const data = { id: searchId, conversationId, criteria, status: 'PARTIAL', warnings: [], options, createdAt: stamp, checkedAt: stamp };
const saved = { id: tripId, conversationId, sourceSearchId: searchId, sourceOptionId: ids[1],
  criteria, option: options[1], savedAt: stamp, conversationUrl: '/results/' + searchId };

const aligned = (values, label) => assert.ok(values.every(value => Math.abs(value - values[0]) < 1),
  label + ': ' + values.map(value => value.toFixed(2)).join(', '));

test('карточки сравнения занимают общие строки по содержимому, все действия равномерно выровнены', async t => {
  const browser = await chromium.launch(process.env.TRIPMIND_CHROME_PATH
    ? { executablePath: process.env.TRIPMIND_CHROME_PATH } : { channel: 'chrome' });
  try {
    for (const width of [1360, 1024, 768, 390, 320]) await t.test(width + ' px', async () => {
      const context = await browser.newContext({ viewport: { width, height: 900 } });
      const noExternalRequests = await localOnly(context, origin);
      try {
        const page = await context.newPage();
        page.setDefaultTimeout(8000);
        let renderedData = data;
        await page.route('**/api/v1/**', route => {
          const path = new URL(route.request().url()).pathname;
          if (path === '/api/v1/me') return route.fulfill({ status: 200,
            headers: { 'X-CSRF-Token': 'alignment-test' }, json: { id: 'example', email: 'layout@example.test' } });
          if (path === '/api/v1/places/cities') return route.fulfill({ json: { cities: [
            { id: 'RU:MOW', name: 'Москва', countryCode: 'RU' }, { id: 'TR:IST', name: 'Стамбул', countryCode: 'TR' },
          ] } });
          if (path === '/api/v1/searches/' + searchId) return route.fulfill({ json: renderedData });
          if (path === '/api/v1/conversations/' + conversationId) return route.fulfill({ json: {
            summary: { id: conversationId, title: 'Маршрут', createdAt: stamp }, messages: [], criteria, searches: [data],
          } });
          if (path === '/api/v1/trips') return route.fulfill({ json: [saved] });
          if (path === '/api/v1/trips/' + tripId) return route.fulfill({ json: saved });
          return route.fulfill({ status: 404, json: { code: 'NOT_FOUND', message: 'Нет записи' } });
        });
        await page.goto(origin + '/results/' + searchId + '?trip=' + tripId);
        const cards = page.getByTestId('search-option');
        await cards.nth(2).waitFor();
        await cards.nth(1).getByRole('button', { name: 'Сохранено: Эконом' }).waitFor();
        await page.waitForFunction(() => Array.from(document.querySelectorAll('.result-option')).some(card => card.classList.contains('bookmark-selected')));
        await page.evaluate(() => document.fonts.ready);
        assert.equal(await cards.getByText('Лучшая цена', { exact: true }).count(), 1);
        assert.equal(await cards.nth(1).getByText('Лучшая цена', { exact: true }).count(), 1);
        assert.equal(await cards.nth(0).getByText('Удобное возвращение', { exact: true }).count(), 1);
        assert.equal(await cards.nth(2).locator('.result-rank-badge').count(), 0);
        assert.equal(await cards.nth(2).locator('.result-rating').count(), 0);
        assert.equal(await cards.nth(0).locator('.result-rating').innerText(), 'Рейтинг: 4.8');
        assert.equal(await cards.nth(0).locator('.result-clock').first().innerText(), '04:00');
        assert.equal(await cards.nth(1).locator('.option-price').evaluate(el => getComputedStyle(el).color), 'rgb(0, 94, 88)');
        assert.notEqual(await cards.nth(0).locator('.result-flights').evaluate(el => getComputedStyle(el).backgroundColor), 'rgba(0, 0, 0, 0)');
        if (width === 1360 && process.env.TRIPMIND_ALIGNMENT_SCREENSHOT) await page.locator('.result-cards').screenshot({ path: process.env.TRIPMIND_ALIGNMENT_SCREENSHOT });
        const positions = await cards.evaluateAll(items => items.map(card => {
          const selectors = [
            'h2', '.option-price', '.result-breakdown > div:nth-child(1)', '.result-breakdown > div:nth-child(1) dd',
            '.result-breakdown > div:nth-child(2)', '.result-breakdown > div:nth-child(2) dd',
            '.option-detail', '.result-local-note', '.result-leg:nth-child(2)', '.result-leg:nth-child(3)',
            '.option-detail > .result-checked', '.result-walk-action', '.result-save-action', '.result-choose-action',
          ];
          const box = element => {
            const r = element.getBoundingClientRect();
            return { x: r.x, y: r.y, width: r.width, height: r.height, bottom: r.bottom,
              scrollWidth: element.scrollWidth, clientWidth: element.clientWidth };
          };
          return { card: box(card), elements: Object.fromEntries(selectors.map(selector => [selector, box(card.querySelector(selector))])) };
        }));
        const rows = [];
        for (const pos of positions) {
          let row = rows.find(items => Math.abs(items[0].card.y - pos.card.y) < 1);
          if (!row) rows.push(row = []);
          row.push(pos);
        }
        assert.deepEqual(rows.map(row => row.length), width > 950 ? [3] : width > 655 ? [2, 1] : [1, 1, 1]);
        for (const row of rows) if (row.length > 1) {
          for (const selector of Object.keys(row[0].elements)) {
            aligned(row.map(pos => pos.elements[selector].y), width + 'px ' + selector + ' top');
          }
          aligned(row.map(pos => pos.card.bottom), 'нижняя граница');
          for (const selector of ['.result-walk-action', '.result-save-action', '.result-choose-action']) {
            aligned(row.map(pos => pos.elements[selector].height), selector + ' height');
          }
        }
        for (const pos of positions) {
          const e = pos.elements;
          const gaps = [
            e['.result-save-action'].y - e['.result-walk-action'].bottom,
            e['.result-choose-action'].y - e['.result-save-action'].bottom,
          ];
          aligned(gaps, width + 'px промежутки между кнопками');
          assert.ok(gaps[0] >= 8, 'Кнопки не должны соприкасаться');
          for (const [selector, box] of Object.entries(e)) {
            assert.ok(box.scrollWidth <= box.clientWidth + 1, width + 'px переполнение: ' + selector);
            assert.ok(box.x >= pos.card.x && box.x + box.width <= pos.card.x + pos.card.width + 1);
          }
        }
        assert.equal(await page.evaluate(() => document.documentElement.scrollWidth > innerWidth), false);
        // В длинной карточке остаются оба рейса и полное название, а выбранный вариант сохраняет действия.
        assert.equal(await cards.nth(0).locator('.result-leg:nth-child(2) li').count(), 2);
        assert.equal(await cards.nth(0).getByRole('heading').innerText(), options[0].title);
        assert.equal(await cards.nth(2).getByRole('region', { name: 'Жильё' }).count(), 0);
        await cards.nth(0).getByRole('button', { name: 'Выбрать для уточнения: ' + options[0].title }).click();
        assert.equal(await cards.nth(0).getByRole('button', { name: 'Выбрать для уточнения: ' + options[0].title }).getAttribute('aria-pressed'), 'true');
        if (width === 1360) {
          // A false ranking reason on an expensive card, or simply the lowest known
          // amount without a backend ranking label, must not manufacture a badge.
          renderedData = { ...data, options: [
            { ...options[0], reason: 'Самая низкая подтверждённая цена среди подходящих вариантов.' },
            { ...options[1], reason: undefined },
            { ...options[2], reason: 'Самая низкая подтверждённая цена среди подходящих вариантов.' },
          ] };
          await page.reload();
          await cards.nth(2).waitFor();
          assert.equal(await cards.getByText('Лучшая цена', { exact: true }).count(), 0);
        }
        noExternalRequests();
        console.log(width + ' px: ' + rows.map(row => row.length).join('+') + ' cards; buttons gaps ' +
          (positions[0].elements['.result-save-action'].y - positions[0].elements['.result-walk-action'].bottom).toFixed(1) + ' px');
      } finally { await context.close(); }
    });
  } finally { await browser.close(); }
});
