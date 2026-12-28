import assert from 'node:assert/strict';
import test from 'node:test';
import { chromium } from 'playwright-core';
import { localOnly, screenshot } from './support/acceptance-browser.mjs';

const origin = process.env.TRIPMIND_TEST_URL ?? 'http://127.0.0.1:4173';
const realAPI = Boolean(process.env.TRIPMIND_T18_STATE_FILE);
const conversationMessagePath = /^\/api\/v1\/conversations\/[0-9a-f-]{36}\/messages$/;
const cid = 'e35176fc-0008-429a-9fa9-8e4ab2f64d0e';
const mid = '5b9ff6f5-133a-472a-8c9c-242912b68881';
const messageRoute = '/api/v1/conversations/' + cid + '/messages';
const now = '2026-12-20T12:00:00Z';

function mockReply(action, text, messageText, extra = {}) {
  return {
    action,
    userMessage: {
      id: 'b96a994d-3b8a-40d3-9ee3-ba7ec943c96b', sequence: 1,
      text: messageText, createdAt: now, role: 'USER',
    },
    assistantMessage: { id: mid, sequence: 2, text, createdAt: now, role: 'ASSISTANT' },
    ...extra,
  };
}

async function scenario(browser, width, manual) {
  const ctx = await browser.newContext({ viewport: { width, height: 900 } });
  const noExternalRequests = await localOnly(ctx, origin);
  try {
    const page = await ctx.newPage();
    page.setDefaultTimeout(8000);
    const calls = [];
    const network = [];
    page.on('request', req => {
      const path = new URL(req.url()).pathname;
      if (path.startsWith('/api/v1/')) {
        network.push({ path, method: req.method() });
        if (realAPI) calls.push({
          path, method: req.method(), headers: req.headers(), body: req.postData() ? req.postDataJSON() : null,
        });
      }
    });
    const pageErrors = [];
    page.on('pageerror', error => pageErrors.push(error.message));
    // Отдельный режим T18 выполняет тот же C через реальный Spring, без подмены.
    if (!realAPI) await page.route('**/api/v1/**', async route => {
      const req = route.request();
      const path = new URL(req.url()).pathname;
      const call = { path, method: req.method(), headers: req.headers(), body: req.postData() ? req.postDataJSON() : null };
      calls.push(call);
      if (path === '/api/v1/places/cities') return route.fulfill({ status: 200, json: { cities: [
        { id: 'RU:MOW', name: 'Москва', countryCode: 'RU' },
        { id: 'TR:IST', name: 'Стамбул', countryCode: 'TR' },
        { id: 'TR:AYT', name: 'Анталья', countryCode: 'TR' },
        { id: 'RU:PEE', name: 'Пермь', countryCode: 'RU' },
        { id: 'VN:DAD', name: 'Дананг', countryCode: 'VN' },
      ] } });
      if (path === '/api/v1/me' && req.method() === 'GET') {
        return route.fulfill({ status: 401, json: { code: 'AUTH_REQUIRED', message: 'Гость' },
          headers: { 'X-CSRF-Token': 'planner-test-csrf', 'Cache-Control': 'no-store' } });
      }
      if (path === '/api/v1/conversations' && req.method() === 'POST') {
        return route.fulfill({ status: 201, json: { id: cid, title: 'Новая поездка', createdAt: now }, headers: { Location: '/api/v1/conversations/' + cid } });
      }
      if (path === messageRoute && req.method() === 'POST') {
        const text = call.body.text;
        if (manual && !call.body.cityChoice) {
          return route.fulfill({ status: 201, json: mockReply('CLARIFY', 'Выберите город назначения.', text, {
            cityChoices: [{ role: 'DESTINATION', cities: [
              { id: 'TR:IST', name: 'Стамбул', countryCode: 'TR', airportCodes: ['IST', 'SAW'], timeZone: 'Europe/Istanbul', center: [28.98, 41.01] },
              { id: 'TR:AYT', name: 'Анталья', countryCode: 'TR', airportCodes: ['AYT'], timeZone: 'Europe/Istanbul', center: [30.71, 36.89] },
            ] }],
          }) });
        }
        const draft = calls.find(item => item.body?.form)?.body.form;
        return route.fulfill({ status: 201, json: mockReply('PROPOSE_SEARCH', 'Параметры получены. Проверьте условия.', text, {
          proposal: { criteria: {
            originCityId: 'RU:MOW', destinationCityId: 'TR:IST', outboundDate: draft.outboundDate,
            returnDate: draft.returnDate, adults: draft.adults,
            budget: draft.budget, stayTypes: draft.stayTypes,
          } },
        }) });
      }
      return route.fulfill({ status: 404, json: { code: 'NOT_FOUND', message: 'Непредвиденный маршрут' } });
    });

    const initialSession = page.waitForResponse(resp => new URL(resp.url()).pathname === '/api/v1/me');
    assert.equal((await page.goto(origin))?.status(), 200);
    assert.equal((await initialSession).status(), 401);
    const formTraffic = () => network.filter(entry => !['/api/v1/me', '/api/v1/places/cities'].includes(entry.path));
    const baseline = formTraffic().length; // GET /me относится к шапке, не к форме.
    const form = page.getByRole('region', { name: 'Параметры поездки' });
    const prompt = form.getByRole('textbox', { name: 'Описание поездки' });
    const tripText = 'Из Москвы в Стамбул, хотим посмотреть Айя-Софию';
    if (!manual) await prompt.fill(tripText);
    await form.getByRole('button', { name: 'Указать вручную' }).click();
    await form.getByRole('textbox', { name: 'Город вылета' }).fill('Москва');
    await form.getByRole('textbox', { name: 'Город назначения' }).fill(manual ? 'Турция' : 'Стамбул');
    const adults = form.getByRole('spinbutton', { name: 'Взрослые' });
    const amount = form.getByRole('spinbutton', { name: 'Общий бюджет' });
    const currency = form.getByRole('combobox', { name: 'Валюта' });
    await adults.fill('3');
    await amount.fill('1540.50');
    await currency.selectOption('USD');

    const housing = form.getByRole('group', { name: 'Тип жилья', exact: true });
    const radios = housing.getByRole('radio');
    await housing.waitFor();
    assert.equal(await radios.count(), 3);
    const any = housing.getByRole('radio', { name: 'Любое' });
    const hotel = housing.getByRole('radio', { name: 'Отель' });
    const apartment = housing.getByRole('radio', { name: 'Квартира' });
    const single = async (expected) => {
      assert.equal(await housing.getByRole('radio', { checked: true }).count(), 1);
      assert.equal(await expected.isChecked(), true);
    };
    await single(any);
    await housing.getByText('Квартира', { exact: true }).click();
    await single(apartment);
    await apartment.press('ArrowLeft');
    await single(hotel);
    assert.equal(await hotel.evaluate(el => document.activeElement === el), true);
    assert.equal(await form.getByText('Жильё', { exact: true }).count(), 0);

    const checkIn = form.getByLabel('Заезд', { exact: true });
    const checkOut = form.getByLabel('Выезд', { exact: true });
    const apply = form.getByRole('button', { name: 'Сохранить', exact: true });
    await checkIn.fill('2028-12-01');
    for (const wrong of ['2027-06-17', '2028-12-01']) {
      await checkOut.fill(wrong);
      const alert = form.getByRole('alert').filter({ hasText: 'Дата выезда должна быть позже даты заезда' });
      await alert.waitFor();
      assert.equal(await apply.isDisabled(), true);
      assert.equal(await checkOut.getAttribute('aria-invalid'), 'true');
      assert.equal(await checkOut.getAttribute('aria-describedby'), await alert.getAttribute('id'));
      const sameWidth = await alert.evaluate(el => {
        const warning = el.getBoundingClientRect();
        const dates = el.parentElement;
        const inDate = dates.querySelector('[name="outboundDate"]').getBoundingClientRect();
        const outDate = dates.querySelector('[name="returnDate"]').getBoundingClientRect();
        return warning.width === dates.getBoundingClientRect().width &&
          inDate.bottom <= warning.top && warning.bottom <= outDate.top &&
          getComputedStyle(el).backgroundColor === 'rgb(133, 30, 44)' &&
          getComputedStyle(el).color === 'rgb(255, 255, 255)' &&
          el.querySelector('[aria-hidden="true"]').textContent.includes('⚠');
      });
      assert.equal(sameWidth, true);
      await checkOut.press('Enter');
      await form.locator('dialog form').evaluate(el => el.requestSubmit());
      await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
      assert.equal(formTraffic().length, baseline, 'Недопустимая дата не должна отправлять даже подготовительные запросы');
      if (realAPI && width === 390 && wrong === '2027-06-17') await screenshot(page, 'date-error.png');
    }

    await checkOut.fill('2028-12-02');
    assert.equal(await form.getByRole('alert').count(), 0);
    assert.equal(await checkOut.getAttribute('aria-invalid'), null);
    assert.equal(await checkOut.getAttribute('aria-describedby'), null);
    assert.equal(await apply.isEnabled(), true);
    assert.equal(await form.locator('textarea').inputValue(), manual ? '' : tripText);
    assert.equal(await adults.inputValue(), '3');
    assert.equal(await amount.inputValue(), '1540.50');
    assert.equal(await currency.inputValue(), 'USD');
    await single(hotel);
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth > innerWidth), false);

    const actual = page.waitForResponse(res =>
      conversationMessagePath.test(new URL(res.url()).pathname) && res.request().method() === 'POST');
    await apply.click();
    const reply = form.getByRole('region', {name: 'Ответ планировщика'});
    await reply.getByRole('log').waitFor();
    let assistantMessageId = mid;
    if (actual) {
      const response = await actual;
      assert.equal(response.status(), 201);
      const decision = await response.json();
      assert.equal(decision.action, manual ? 'CLARIFY' : 'PROPOSE_SEARCH');
      assistantMessageId = decision.assistantMessage.id;
    }
    const submits = () => calls.filter(c => conversationMessagePath.test(c.path));
    assert.equal(calls.filter(c => c.path === '/api/v1/conversations' && c.method === 'POST').length, 1);
    assert.equal(submits().length, 1);
    if (realAPI) assert.ok(submits()[0].headers['x-csrf-token']);
    else assert.equal(submits()[0].headers['x-csrf-token'], 'planner-test-csrf');
    assert.match(submits()[0].headers['idempotency-key'], /^[0-9a-f-]{36}$/);
    assert.deepEqual(submits()[0].body, {
      text: manual ? 'Подберите поездку по параметрам формы.' : tripText,
      form: {
        originText: 'Москва', destinationText: manual ? 'Турция' : 'Стамбул',
        outboundDate: '2028-12-01', returnDate: '2028-12-02',
        adults: 3, budget: { amount: 1540.5, currency: 'USD' }, stayTypes: ['HOTEL'],
      },
    });
    if (manual) {
      await reply.getByRole('button', { name: 'Стамбул · TR' }).click();
      await reply.getByRole('button', { name: 'Подтвердить и запустить подбор' }).waitFor();
      assert.equal(submits().length, 2);
      assert.equal(submits()[1].body.form, undefined);
      assert.deepEqual(submits()[1].body.cityChoice, { role: 'DESTINATION', cityId: 'TR:IST', assistantMessageId });
      assert.notEqual(submits()[0].headers['idempotency-key'], submits()[1].headers['idempotency-key']);
      assert.equal(calls.filter(c => c.path === '/api/v1/conversations' && c.method === 'POST').length, 1);
    }
    assert.equal(calls.some(c => c.path === '/api/v1/searches'), false, 'Нужен следующий явный шаг, а не немедленный поиск');
    assert.deepEqual(pageErrors, []);
    noExternalRequests();
  } finally {
    await ctx.close();
  }
}

test(realAPI ? 'C1 и C2 в Chrome и реальном Spring' : 'C1 и C2 в настоящем Chrome, API подменён по контракту', async t => {
  const browser = await chromium.launch(process.env.TRIPMIND_CHROME_PATH
    ? { executablePath: process.env.TRIPMIND_CHROME_PATH }
    : { channel: 'chrome' });
  try {
    await t.test('1360 px · свободный запрос', () => scenario(browser, 1360, false));
    await t.test('390 px · ручное направление и выбор города', () => scenario(browser, 390, true));
  } finally {
    await browser.close();
  }
});
