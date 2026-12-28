import assert from 'node:assert/strict';
import test from 'node:test';
import { chromium } from 'playwright-core';
import { localOnly } from './support/acceptance-browser.mjs';

const origin = process.env.TRIPMIND_TEST_URL ?? 'http://127.0.0.1:4173';
const conversationId = 'e35176fc-0008-429a-9fa9-8e4ab2f64d0e';
const assistantId = '5b9ff6f5-133a-472a-8c9c-242912b68881';
const names = [
  { id: 'VN:DAD', name: 'Дананг', countryCode: 'VN' },
  { id: 'VN:HAN', name: 'Ханой', countryCode: 'VN' },
  { id: 'VN:NHA', name: 'Нячанг', countryCode: 'VN' },
  { id: 'VN:SGN', name: 'Хошимин', countryCode: 'VN' },
];
const perm = { id: 'RU:PEE', name: 'Пермь', countryCode: 'RU' };

test('каталог: страна, один взрослый и выбор любого города из ответа сервера', async () => {
  const browser = await chromium.launch(process.env.TRIPMIND_CHROME_PATH
    ? { executablePath: process.env.TRIPMIND_CHROME_PATH } : { channel: 'chrome' });
  try {
    const context = await browser.newContext({ viewport: { width: 320, height: 844 } });
    const noExternalRequests = await localOnly(context, origin);
    const page = await context.newPage();
    const dialogs = [];
    let searches = 0;
    let catalogReads = 0;
    const cities = [{ id: 'RU:MOW', name: 'Москва', countryCode: 'RU' }];
    const ts = '2026-12-21T17:00:00Z';
    await page.route('**/api/v1/**', async route => {
      const request = route.request();
      const path = new URL(request.url()).pathname;
      if (path === '/api/v1/places/cities') { catalogReads++; return route.fulfill({ json: { cities } }); }
      if (path === '/api/v1/me') return route.fulfill({ status: 401,
        headers: { 'X-CSRF-Token': 'catalog-test' }, json: { code: 'AUTH_REQUIRED', message: 'Гость' } });
      if (path === '/api/v1/conversations') return route.fulfill({ status: 201, json: { id: conversationId } });
      if (path === '/api/v1/searches') searches++;
      if (path === '/api/v1/conversations/' + conversationId + '/messages') {
        const body = request.postDataJSON();
        dialogs.push(body);
        const selected = body.cityChoice;
        if (selected) cities.push(names.find(city => city.id === selected.cityId));
        else cities.push(perm);
        return route.fulfill({ status: 201, json: {
          action: 'CLARIFY',
          userMessage: { id: 'user-' + dialogs.length, sequence: 1, text: body.text, role: 'USER', createdAt: ts },
          assistantMessage: { id: selected ? 'later' : assistantId, sequence: 2,
            text: selected ? 'Укажите даты, жильё и бюджет.' : 'Выберите город во Вьетнаме.', role: 'ASSISTANT', createdAt: ts },
          criteriaDraft: { originCityId: 'RU:PEE', adults: 1, periodHint: 'NEW_YEAR',
            ...(selected ? { destinationCityId: selected.cityId } : { destinationText: 'Вьетнам' }) },
          missingFields: ['outboundDate', 'returnDate', 'budget', 'stayTypes'],
          ...(!selected && { cityChoices: [{ role: 'DESTINATION', cities: names }] }),
        } });
      }
      return route.fulfill({ status: 404, json: { code: 'NOT_FOUND', message: 'Неожиданный маршрут' } });
    });
    await page.goto(origin);
    await page.getByRole('textbox', { name: 'Описание поездки' }).fill('Из Перми во Вьетнам на Новый год, лечу один');
    await page.getByRole('button', { name: 'Отправить', exact: true }).click();
    const summary = page.locator('.trip-summary');
    await summary.getByText('Пермь → Вьетнам', { exact: true }).waitFor();
    await summary.getByText('Взрослых · 1', { exact: true }).waitFor();
    await summary.getByText('На Новый год', { exact: true }).waitFor();
    assert.equal(await page.getByRole('group', { name: 'Число взрослых' }).count(), 0);
    for (const city of names) await page.getByRole('button', { name: city.name + ' · VN' }).waitFor();
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth > innerWidth), false);
    const refreshed = page.waitForResponse(response => new URL(response.url()).pathname === '/api/v1/places/cities');
    await page.getByRole('button', { name: 'Дананг · VN' }).click();
    await refreshed;
    await summary.getByText('Пермь → Дананг', { exact: true }).waitFor();
    await summary.getByText('Взрослых · 1', { exact: true }).waitFor();
    await summary.getByText('На Новый год', { exact: true }).waitFor();
    assert.deepEqual(dialogs[1].cityChoice, { role: 'DESTINATION', cityId: 'VN:DAD', assistantMessageId: assistantId });
    assert.equal(searches, 0);
    assert.ok(catalogReads >= 3, 'обнаруженные сервером города должны обновить кэш');
    noExternalRequests();
  } finally { await browser.close(); }
});

test('ручной режим разрешает новое название через беседу до явного запуска поиска', async () => {
  const browser = await chromium.launch(process.env.TRIPMIND_CHROME_PATH
    ? { executablePath: process.env.TRIPMIND_CHROME_PATH } : { channel: 'chrome' });
  try {
    const context = await browser.newContext();
    const noExternalRequests = await localOnly(context, origin);
    const page = await context.newPage();
    const ts = '2026-12-21T17:00:00Z';
    const cities = [perm];
    const replies = [];
    let searches = 0;
    await page.route('**/api/v1/**', async route => {
      const request = route.request();
      const path = new URL(request.url()).pathname;
      if (path === '/api/v1/places/cities') return route.fulfill({ json: { cities } });
      if (path === '/api/v1/me') return route.fulfill({ status: 401,
        headers: { 'X-CSRF-Token': 'catalog-test' }, json: { code: 'AUTH_REQUIRED', message: 'Гость' } });
      if (path === '/api/v1/conversations/' + conversationId && request.method() === 'GET')
        return route.fulfill({ json: { summary: { id: conversationId, title: 'Диалог', createdAt: ts }, messages: [], searches: [] } });
      if (path === '/api/v1/searches') searches++;
      if (path === '/api/v1/conversations/' + conversationId + '/messages') {
        const body = request.postDataJSON();
        replies.push(body);
        if (body.form) {
          cities.push({ id: 'JP:KIX', name: 'Осака', countryCode: 'JP' });
        }
        return route.fulfill({ status: 201, json: {
          action: 'MANUAL_MODE',
          userMessage: { id: 'user-' + replies.length, sequence: 2 * replies.length - 1,
            text: body.text, role: 'USER', createdAt: ts },
          assistantMessage: { id: 'assistant-' + replies.length, sequence: 2 * replies.length,
            text: 'Продолжите вручную.', role: 'ASSISTANT', createdAt: ts },
          ...(body.form && { criteriaDraft: {
            originCityId: body.form.originCityId, destinationCityId: 'JP:KIX',
            outboundDate: body.form.outboundDate, returnDate: body.form.returnDate,
            adults: body.form.adults, budget: body.form.budget, stayTypes: body.form.stayTypes,
          } }),
        } });
      }
      return route.fulfill({ status: 404, json: { code: 'NOT_FOUND', message: 'Неожиданный маршрут' } });
    });
    await page.goto(origin + '/results?conversation=' + conversationId + '#search-chat');
    await page.getByLabel('Ваше уточнение').fill('Подберите поездку.');
    await page.getByRole('button', { name: 'Отправить уточнение' }).click();
    const manual = page.getByRole('region', { name: 'Ручная форма' });
    await manual.getByRole('combobox', { name: 'Город отправления' }).selectOption(perm.id);
    await manual.getByRole('combobox', { name: 'Город назначения' }).selectOption({ label: 'Другой город' });
    await manual.getByLabel('Название города назначения').fill('Osaka');
    await manual.getByLabel('Дата вылета').fill('2027-06-10');
    await manual.getByLabel('Дата возвращения').fill('2027-06-17');
    await manual.getByLabel('Взрослые').fill('1');
    await manual.getByLabel('Общий бюджет').fill('150000');
    await manual.getByRole('button', { name: 'Проверить ручные условия' }).click();
    await manual.getByRole('combobox', { name: 'Город назначения' }).locator('option:checked').filter({ hasText: 'Осака' }).waitFor({ state: 'attached' });
    assert.deepEqual(replies[1].form, {
      originCityId: 'RU:PEE', destinationText: 'Osaka', outboundDate: '2027-06-10', returnDate: '2027-06-17',
      adults: 1, budget: { amount: 150000, currency: 'RUB' }, stayTypes: ['HOTEL', 'APARTMENT'],
    });
    assert.equal(await manual.getByLabel('Взрослые').inputValue(), '1');
    assert.equal(await manual.getByLabel('Общий бюджет').inputValue(), '150000');
    assert.equal(await page.getByRole('button', { name: 'Запустить ручной подбор' }).count(), 0);
    await manual.getByRole('button', { name: 'Проверить ручные условия' }).click();
    await page.getByText('Ручной подбор: Пермь → Осака.', { exact: false }).waitFor();
    await page.getByRole('button', { name: 'Запустить ручной подбор' }).waitFor();
    assert.equal(searches, 0);
    noExternalRequests();
  } finally { await browser.close(); }
});
