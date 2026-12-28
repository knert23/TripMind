import assert from 'node:assert/strict';
import test from 'node:test';
import { chromium } from 'playwright-core';
import { localOnly } from './support/acceptance-browser.mjs';

const origin = process.env.TRIPMIND_TEST_URL ?? 'http://127.0.0.1:4173';
const conversationId = 'e35176fc-0008-429a-9fa9-8e4ab2f64d0e';
const ts = '2026-12-21T17:00:00Z';
const perm = { id: 'RU:PEE', name: 'Пермь', countryCode: 'RU' };
const capeTown = { id: 'ZA:CPT', name: 'Кейптаун', countryCode: 'ZA' };
const core = {
  originCityId: perm.id, outboundDate: '2027-01-02', returnDate: '2027-01-12', adults: 1,
  budget: { amount: 150000, currency: 'RUB' }, stayTypes: ['HOTEL', 'APARTMENT'],
};
const pending = { ...core, destinationText: 'ЮАР', pendingRecommendation: {
  city: 'Кейптаун', reason: 'Природа, город и побережье', countryCode: 'ZA',
  status: 'GEO_TIMEOUT', attempts: 1, retryable: true,
} };
const verified = { ...core, destinationCityId: capeTown.id };

test('неподтверждённая рекомендация сохраняется и проверяется в том же диалоге без поиска цен', async t => {
  const browser = await chromium.launch(process.env.TRIPMIND_CHROME_PATH
    ? { executablePath: process.env.TRIPMIND_CHROME_PATH } : { channel: 'chrome' });
  try {
    for (const restored of [false, true]) await t.test(restored ? 'восстановленный диалог, повтор недоступен после лимита' : 'новый диалог, успешная проверка', async () => {
      const context = await browser.newContext({ viewport: { width: 390, height: 844 } });
      const noExternalRequests = await localOnly(context, origin);
      try {
        const page = await context.newPage();
        page.setDefaultTimeout(8000);
        const messages = [], cities = [perm];
        let searches = 0, creations = 0;
        await page.route('**/api/v1/**', async route => {
          const req = route.request(), path = new URL(req.url()).pathname;
          if (path === '/api/v1/places/cities') return route.fulfill({ json: { cities } });
          if (path === '/api/v1/me') return route.fulfill({ status: 401,
            headers: { 'X-CSRF-Token': 'recommendation-test' }, json: { code: 'AUTH_REQUIRED', message: 'Гость' } });
          if (path === '/api/v1/searches') searches++;
          if (path === '/api/v1/conversations' && req.method() === 'POST') {
            creations++;
            return route.fulfill({ status: 201, json: { id: conversationId } });
          }
          if (path === '/api/v1/conversations/' + conversationId && req.method() === 'GET') {
            return route.fulfill({ json: { summary: { id: conversationId, title: 'Диалог', createdAt: ts },
              messages: [], searches: [], criteriaDraft: pending } });
          }
          if (path === '/api/v1/conversations/' + conversationId + '/messages') {
            const body = req.postDataJSON();
            messages.push({ body, key: req.headers()['idempotency-key'] });
            const retry = body.text === 'повтори проверку';
            if (retry && !restored) cities.push(capeTown);
            const next = retry ? (restored ? { ...pending, pendingRecommendation: {
              ...pending.pendingRecommendation, attempts: 2, retryable: false,
            } } : verified) : pending;
            return route.fulfill({ status: 201, json: {
              action: retry && !restored ? 'PROPOSE_SEARCH' : 'CLARIFY',
              userMessage: { id: 'user-' + messages.length, sequence: 2 * messages.length - 1, text: body.text, role: 'USER', createdAt: ts },
              assistantMessage: { id: 'assistant-' + messages.length, sequence: 2 * messages.length,
                text: retry && !restored ? 'Город проверен. Подтвердите условия.' : 'Предлагаю Кейптаун, проверка временно недоступна.',
                role: 'ASSISTANT', createdAt: ts },
              criteriaDraft: next,
              ...(retry && !restored && { proposal: { criteria: verified } }),
            } });
          }
          return route.fulfill({ status: 404, json: { code: 'NOT_FOUND', message: 'Неожиданный маршрут' } });
        });
        if (restored) {
          await page.goto(origin + '/results?conversation=' + conversationId + '#search-chat');
        } else {
          await page.goto(origin);
          await page.getByRole('textbox', { name: 'Описание поездки' }).fill('Из Перми в ЮАР, выбери город. Лечу один, 2–12 января 2027, бюджет 150000 руб.');
          await page.getByRole('button', { name: 'Отправить', exact: true }).click();
        }
        const card = page.getByRole('region', { name: 'Рекомендация города' });
        await card.getByRole('heading', { name: /Кейптаун.*Южно-Африканская Республика|Кейптаун.*ЮАР/i }).waitFor();
        await card.getByText('Город не подтверждён.', { exact: true }).waitFor();
        await card.getByText(/Подбор не запущен/).waitFor();
        const summary = page.locator('.trip-summary');
        await summary.getByText('Взрослых · 1', { exact: true }).waitFor();
        await summary.getByText(/150\s?000 RUB/).waitFor();
        await summary.getByText('Страна назначения · ЮАР', { exact: true }).waitFor();
        assert.equal(await summary.getByText(/→ Кейптаун/).count(), 0);
        assert.equal(await page.getByRole('button', { name: 'Подтвердить и запустить подбор' }).count(), 0);
        const button = card.getByRole('button', { name: 'Повторить проверку города' });
        const accepted = page.waitForResponse(response => new URL(response.url()).pathname.endsWith('/messages'));
        await button.evaluate(el => { el.click(); el.click(); });
        await accepted;
        if (restored) {
          await button.waitFor({ state: 'detached' });
          await card.getByText('Город не подтверждён.', { exact: true }).waitFor();
          assert.equal(await page.getByRole('button', { name: 'Подтвердить и запустить подбор' }).count(), 0);
        } else {
          await card.waitFor({ state: 'detached' });
          await page.getByRole('button', { name: 'Подтвердить и запустить подбор' }).waitFor();
          await summary.getByText('Пермь → Кейптаун', { exact: true }).waitFor();
        }
        await summary.getByText('Взрослых · 1', { exact: true }).waitFor();
        await summary.getByText(/150\s?000 RUB/).waitFor();
        const retries = messages.filter(entry => entry.body.text === 'повтори проверку');
        assert.equal(retries.length, 1);
        assert.deepEqual(retries[0].body, { text: 'повтори проверку' });
        assert.match(retries[0].key, /^[0-9a-f-]{36}$/);
        assert.equal(creations, restored ? 0 : 1);
        assert.equal(searches, 0);
        noExternalRequests();
      } finally { await context.close(); }
    });
  } finally { await browser.close(); }
});
