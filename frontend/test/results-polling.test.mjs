import assert from 'node:assert/strict';
import test from 'node:test';
import { chromium } from 'playwright-core';

const origin = process.env.TRIPMIND_TEST_URL ?? 'http://127.0.0.1:4173';
const first = 'b96a994d-3b8a-40d3-9ee3-ba7ec943c96b';
const second = 'cf8b820a-b35b-430f-ae14-0e81bab07514';
const conversationId = 'e35176fc-0008-429a-9fa9-8e4ab2f64d0e';
const proposalId = '5b9ff6f5-133a-472a-8c9c-242912b68881';
const statusUrl = id => '/api/v1/searches/' + id;
const t0 = '2026-12-20T12:00:00Z';
const criteria = {
  originCityId: 'RU:MOW', destinationCityId: 'TR:IST', outboundDate: '2027-06-10', returnDate: '2027-06-17',
  adults: 2, budget: { amount: 1200, currency: 'USD' }, stayTypes: ['HOTEL', 'APARTMENT'],
};
const warning = (message, code = 'SOURCE_TIMEOUT', source = 'SEARCH') => ({ code, source, message });
const option = {
  id: 'fa75f8f1-a21e-4fd3-911e-0bf3f116b6f3', title: 'Только билет',
  price: { status: 'PARTIAL', originalRoundTrip: { amount: 771, currency: 'USD' }, exchangeRates: [] }, checkedAt: t0,
};
function payload(id, status, warningMessage) {
  return {
    id, conversationId, criteria, status, options: status === 'PARTIAL' ? [option] : [],
    warnings: warningMessage ? [warning(warningMessage)] : [], createdAt: t0,
    ...(['COMPLETED', 'PARTIAL', 'FAILED'].includes(status) && { checkedAt: t0 }),
  };
}
function proposal(text) {
  return {
    userMessage: { id: first, sequence: 1, role: 'USER', text, createdAt: t0 },
    assistantMessage: { id: proposalId, sequence: 2, role: 'ASSISTANT', text: 'Предложение готово.', createdAt: t0 },
    action: 'PROPOSE_SEARCH', proposal: { criteria },
  };
}
const terms = {
  COMPLETED: 'Подбор завершён',
  PARTIAL: 'Подбор завершён с неполными данными',
  FAILED: 'Не удалось завершить подбор',
};
const wait = ms => new Promise(resolve => setTimeout(resolve, ms));

async function setMock(page, statusHandler, startHandler) {
  const calls = { polls: [], starts: [] };
  await page.route('**/api/v1/**', async route => {
    const request = route.request();
    const path = new URL(request.url()).pathname;
    const method = request.method();
    const body = request.postData() ? request.postDataJSON() : null;
    if (path === '/api/v1/places/cities') return route.fulfill({ status: 200, json: { cities: [
        { id: 'RU:MOW', name: 'Москва', countryCode: 'RU' },
        { id: 'TR:IST', name: 'Стамбул', countryCode: 'TR' },
        { id: 'TR:AYT', name: 'Анталья', countryCode: 'TR' },
        { id: 'RU:PEE', name: 'Пермь', countryCode: 'RU' },
        { id: 'VN:DAD', name: 'Дананг', countryCode: 'VN' },
      ] } });
      if (path === '/api/v1/me') return route.fulfill({
      status: 401, json: { code: 'AUTH_REQUIRED', message: 'Гость' }, headers: { 'X-CSRF-Token': 't15-local' },
    });
    if (path === '/api/v1/conversations' && method === 'POST') return route.fulfill({
      status: 201, json: { id: conversationId, title: 'Новая поездка', createdAt: t0 },
    });
    if (path === '/api/v1/conversations/' + conversationId + '/messages' && method === 'POST') {
      return route.fulfill({ status: 201, json: proposal(body.text) });
    }
    if (path === '/api/v1/searches' && method === 'POST') {
      calls.starts.push({ body, key: request.headers()['idempotency-key'] });
      const outcome = startHandler ? startHandler(calls.starts.length) : { id: second };
      if (outcome.lost) return route.abort('failed');
      return route.fulfill({ status: 202, json: {
        id: outcome.id, conversationId, status: 'PENDING', statusUrl: statusUrl(outcome.id),
      }, headers: { Location: statusUrl(outcome.id) } });
    }
    if (path.startsWith('/api/v1/searches/') && method === 'GET') {
      const id = path.split('/').at(-1);
      calls.polls.push({ id, at: Date.now() });
      const count = calls.polls.filter(entry => entry.id === id).length;
      const data = await statusHandler(id, count);
      try {
        if (data?.networkFailure) await route.abort('failed');
        else if (data?.httpStatus) await route.fulfill({ status: data.httpStatus,
          json: { code: 'UNAVAILABLE', message: 'Временная ошибка проверки состояния' } });
        else await route.fulfill({ status: 200, json: data });
      }
      catch (error) { if (!/closed|intercept|cancel/i.test(String(error))) throw error; }
      return;
    }
    return route.fulfill({ status: 404, json: { code: 'NOT_FOUND', message: 'Неожиданный маршрут' } });
  });
  return calls;
}
async function readyProposal(page) {
  await page.getByRole('textbox', { name: 'Описание поездки' }).fill('Из Москвы в Стамбул');
  await page.getByRole('button', { name: 'Отправить', exact: true }).click();
  const confirm = page.getByRole('button', { name: 'Подтвердить и запустить подбор' });
  await confirm.waitFor();
  return confirm;
}

test('настоящее окно Chrome с управляемым OpenAPI-моком T15', async t => {
  const browser = await chromium.launch(process.env.TRIPMIND_CHROME_PATH
    ? { executablePath: process.env.TRIPMIND_CHROME_PATH } : { channel: 'chrome' });
  try {
    for (const status of Object.keys(terms)) {
      await t.test('PENDING → RUNNING → ' + status + ', затем опрос прекращён', async () => {
        const page = await browser.newPage();
        page.setDefaultTimeout(8000);
        try {
          const calls = await setMock(page, (id, n) => payload(id, ['PENDING', 'RUNNING', status][n - 1] ?? status));
          await page.goto(origin + '/results/' + first);
          await page.getByText('Подбор в очереди', { exact: true }).waitFor();
          await page.getByText('Подбираем перелёт и жильё', { exact: true }).waitFor();
          await page.getByText(terms[status], { exact: true }).waitFor();
          if (status === 'PARTIAL') await page.getByText('Итог не подтверждён', { exact: true }).waitFor();
          assert.equal(await page.getByRole('region', { name: 'Уточнить поездку' }).count(), 1);
          await wait(1250);
          assert.equal(calls.polls.length, 3);
          assert.ok(calls.polls[1].at - calls.polls[0].at >= 900);
          assert.ok(calls.polls[2].at - calls.polls[1].at >= 900);
        } finally { await page.close(); }
      });
    }
    await t.test('опрос переживает пять минут ожидания и временные HTTP/сетевые сбои без создания нового подбора', async () => {
      const page = await browser.newPage();
      page.setDefaultTimeout(8000);
      try {
        await page.clock.install({ time: new Date(t0) });
        const calls = await setMock(page, (id,n) => [
          payload(id,'PENDING'), payload(id,'RUNNING'), {httpStatus:503},
          {httpStatus:429}, {networkFailure:true}, payload(id,'RUNNING'), payload(id,'PARTIAL'),
        ][n-1] ?? payload(id,'PARTIAL'));
        await page.goto(origin + '/results/' + first);
        await page.getByText('Подбор в очереди', {exact:true}).waitFor();
        const started = await page.evaluate(() => Date.now());
        const step = async (n, elapsed = 60_000) => {
          const received = page.waitForRequest(req => new URL(req.url()).pathname === statusUrl(first) && req.method() === 'GET');
          await page.clock.fastForward(elapsed);
          await received;
          // Let the fetch promise settle and schedule the next timer.
          for (let k=0;k<40 && calls.polls.length<n;k++) await wait(25);
          assert.equal(calls.polls.length,n);
          await wait(150);
        };
        await step(2);
        await page.getByText('Подбираем перелёт и жильё', {exact:true}).waitFor();
        await step(3);
        await page.getByText(/Повторяем проверку автоматически/).waitFor();
        assert.equal(await page.getByText('Подбираем перелёт и жильё', {exact:true}).count(),1);
        await step(4);
        await step(5);
        await step(6);
        await page.getByText('Подбираем перелёт и жильё', {exact:true}).waitFor();
        assert.equal(await page.getByText(/Повторяем проверку автоматически/).count(),0);
        await step(7);
        await page.getByText(terms.PARTIAL, {exact:true}).waitFor();
        await page.getByText('Только билет', {exact:true}).waitFor();
        assert.ok((await page.evaluate(() => Date.now())) - started >= 300_000);
        await page.clock.fastForward(60_000);
        await wait(100);
        assert.equal(calls.polls.length,7);
        assert.equal(calls.starts.length,0,'only existing status GETs; never a new POST');
        assert.equal(page.url(), origin + '/results/' + first);
      } finally { await page.close(); }
    });
    await t.test('зависший GET отменяется, продолжаем ждать ту же задачу; закрытый доступ не опрашивается', async () => {
      const page = await browser.newPage();
      page.setDefaultTimeout(8000);
      let release;
      const hung = new Promise(resolve => { release = resolve; });
      try {
        await page.clock.install({time:new Date(t0)});
        const calls=await setMock(page,async (id,n) => {
          if (n===1) return payload(id,'RUNNING');
          if (n===2) { await hung; return payload(id,'RUNNING'); }
          return payload(id,'PARTIAL');
        });
        await page.goto(origin + '/results/' + first);
        await page.getByText('Подбираем перелёт и жильё',{exact:true}).waitFor();
        const secondRequest = page.waitForRequest(req => new URL(req.url()).pathname===statusUrl(first));
        await page.clock.fastForward(1100);
        await secondRequest;
        await page.clock.fastForward(20_000);
        await page.getByText(/Повторяем проверку автоматически/).waitFor();
        const thirdRequest=page.waitForRequest(req=>new URL(req.url()).pathname===statusUrl(first));
        await page.clock.fastForward(2100);
        await thirdRequest;
        await page.getByText(terms.PARTIAL,{exact:true}).waitFor();
        release();
        assert.equal(calls.polls.length,3);
        assert.equal(calls.starts.length,0);
        await page.clock.fastForward(60_000);
        assert.equal(calls.polls.length,3);
      } finally { release(); await page.close(); }
      const denied=await browser.newPage();
      try {
        await denied.clock.install({time:new Date(t0)});
        const calls=await setMock(denied,()=>({httpStatus:404}));
        await denied.goto(origin+'/results/'+first);
        await denied.getByText('Подбор не найден или больше недоступен в этой сессии.',{exact:true}).waitFor();
        await denied.clock.fastForward(60_000);
        assert.equal(calls.polls.length,1);
        assert.equal(calls.starts.length,0);
      } finally { await denied.close(); }
    });
    await t.test('уход отменяет запланированный запрос', async () => {
      const page = await browser.newPage();
      page.setDefaultTimeout(8000);
      try {
        const calls = await setMock(page, id => payload(id, 'PENDING'));
        await page.goto(origin + '/results/' + first);
        await page.getByText('Подбор в очереди', { exact: true }).waitFor();
        await page.getByRole('link', { name: /К планированию/ }).last().click();
        await page.waitForURL(origin + '/');
        await wait(1250);
        assert.equal(calls.polls.length, 1);
      } finally { await page.close(); }
    });
    await t.test('уже отправленный старый ответ не заменяет новую выдачу; потерянный 202 повторяется прежним ключом', async () => {
      const page = await browser.newPage();
      page.setDefaultTimeout(8000);
      let release;
      const old = new Promise(resolve => { release = resolve; });
      try {
        const calls = await setMock(page, async (id, n) => {
          if (id === first) {
            if (n === 1) return payload(id, 'RUNNING', 'Старый подбор в работе');
            await old;
            return payload(id, 'COMPLETED', 'Запоздалый старый ответ');
          }
          return payload(id, 'COMPLETED', 'Новая выдача сохранена');
        }, n => n === 1 ? { lost: true } : { id: second });
        const oldPoll = page.waitForRequest(req => new URL(req.url()).pathname === statusUrl(first) &&
          calls.polls.some(x => x.id === first));
        await page.goto(origin + '/results/' + first);
        await page.getByText('Старый подбор в работе', { exact: true }).waitFor();
        await oldPoll;
        await page.getByRole('link', { name: /К планированию/ }).last().click();
        await page.waitForURL(origin + '/');
        const confirm = await readyProposal(page);
        assert.equal(calls.starts.length, 0);
        await confirm.click();
        const retry = page.getByRole('button', { name: 'Повторить запуск подбора' });
        await retry.waitFor();
        await retry.click();
        await page.waitForURL(origin + '/results/' + second);
        await page.getByText('Новая выдача сохранена', { exact: true }).waitFor();
        release();
        await wait(1250);
        assert.equal(await page.getByText('Новая выдача сохранена').count(), 1);
        assert.equal(await page.getByText('Запоздалый старый ответ').count(), 0);
        assert.equal(calls.polls.filter(x => x.id === first).length, 2);
        assert.equal(calls.polls.filter(x => x.id === second).length, 1);
        assert.equal(calls.starts.length, 2);
        assert.deepEqual(calls.starts[0], calls.starts[1]);
        assert.match(calls.starts[0].key, /^[0-9a-f-]{36}$/);
        assert.deepEqual(calls.starts[0].body, { mode: 'SEARCH', conversationId, criteria, proposalMessageId: proposalId });
      } finally {
        release();
        await page.close();
      }
    });
  } finally { await browser.close(); }
});
