import assert from 'node:assert/strict';
import test from 'node:test';
import { chromium } from 'playwright-core';

// Run only against a real Spring test-profile server backed by an isolated PostgreSQL.
const origin = process.env.TRIPMIND_TEST_URL;
const cid = /^[0-9a-f-]{36}$/;
const messageRoute = /^\/api\/v1\/conversations\/([0-9a-f-]{36})\/messages$/;
const datesAndBudget = {
  outboundDate: '2027-06-10', returnDate: '2027-06-17',
  adults: 3, budget: { amount: 1550.25, currency: 'USD' },
};
const plannerRegion = { name: 'Параметры поездки' };

async function fillTrip(form, manual) {
  await form.getByRole('button', { name: 'Указать вручную' }).click();
  if (manual) {
    await form.getByRole('textbox', { name: 'Город вылета' }).fill('Москва');
    await form.getByRole('textbox', { name: 'Город назначения' }).fill('Стамбул');
  }
  await form.getByLabel('Заезд', { exact: true }).fill(datesAndBudget.outboundDate);
  await form.getByLabel('Выезд', { exact: true }).fill(datesAndBudget.returnDate);
  await form.getByRole('spinbutton', { name: 'Взрослые' }).fill(String(datesAndBudget.adults));
  await form.getByRole('spinbutton', { name: 'Общий бюджет' }).fill(String(datesAndBudget.budget.amount));
  await form.getByRole('combobox', { name: 'Валюта' }).selectOption(datesAndBudget.budget.currency);
  await form.getByRole('group', { name: 'Тип жилья', exact: true }).getByText('Отель', { exact: true }).click();
}

async function openPlanner(context) {
  const page = await context.newPage();
  page.setDefaultTimeout(8000);
  const initialSession = page.waitForResponse(response =>
    new URL(response.url()).pathname === '/api/v1/me' && response.request().method() === 'GET');
  assert.equal((await page.goto(origin))?.status(), 200);
  assert.equal((await initialSession).status(), 401);
  const form = page.getByRole('region', plannerRegion);
  await form.waitFor();
  return { page, form };
}

async function send(page, form, creates) {
  const expectMethodAt = (pathname, method) => resp => pathname.test(new URL(resp.url()).pathname) && resp.request().method() === method;
  const created = creates ? page.waitForResponse(expectMethodAt(/^\/api\/v1\/conversations$/, 'POST')) : undefined;
  const reply = page.waitForResponse(expectMethodAt(messageRoute, 'POST'));
  await form.getByRole('button', { name: await form.getByRole('dialog').isVisible() ? 'Сохранить' : 'Отправить', exact: true }).click();
  const res = await reply;
  assert.equal(res.status(), 201, await res.text());
  const id = new URL(res.url()).pathname.match(messageRoute)?.[1];
  assert.match(id, cid);
  if (created) {
    const response = await created;
    assert.equal(response.status(), 201, await response.text());
    assert.equal((await response.json()).id, id);
  }
  const headers = await res.request().allHeaders();
  assert.ok(headers['x-csrf-token']);
  assert.match(headers['idempotency-key'], cid);
  const decision = await res.json();
  await form.getByRole('region', { name: 'Ответ планировщика' })
    .getByText(decision.assistantMessage.text, { exact: true }).waitFor();
  return { id, request: res.request().postDataJSON(), decision };
}

const expected = {
  originCityId: 'RU:MOW', destinationCityId: 'TR:IST',
  ...datesAndBudget, stayTypes: ['HOTEL'],
};

async function persisted(context, page, original, expectedCount, firstText) {
  const path = '/api/v1/conversations/' + original.id;
  const before = await context.request.get(origin + path);
  assert.equal(before.status(), 200, await before.text());
  const snapshot = await before.json();
  assert.equal(snapshot.summary.id, original.id);
  assert.deepEqual(snapshot.criteria, expected);
  assert.equal(snapshot.messages[0].text, firstText);
  assert.deepEqual(snapshot.messages.at(-1), original.decision.assistantMessage);
  assert.deepEqual(snapshot.messages.map(m => m.sequence), Array.from({ length: expectedCount }, (_, i) => i + 1));
  assert.deepEqual(snapshot.messages.map(m => m.role), Array.from({ length: expectedCount }, (_, i) => i % 2 ? 'ASSISTANT' : 'USER'));
  assert.deepEqual(snapshot.searches, []);
  assert.equal((await page.reload())?.status(), 200);
  await page.getByRole('heading', { name: 'Куда поедем?' }).waitFor();
  const after = await context.request.get(origin + path);
  assert.equal(after.status(), 200, await after.text());
  assert.deepEqual(await after.json(), snapshot);
}

test('Planner → настоящий Spring T07 → изолированная PostgreSQL', { skip: !origin && 'Укажите TRIPMIND_TEST_URL для отдельного серверного окружения' }, async t => {
  const browser = await chromium.launch(process.env.TRIPMIND_CHROME_PATH
    ? { executablePath: process.env.TRIPMIND_CHROME_PATH } : { channel: 'chrome' });
  try {
    let manualConversation;
    await t.test('ручной ввод даёт предложение, история остаётся после reload', async () => {
      const context = await browser.newContext({ viewport: { width: 1360, height: 900 } });
      try {
        const { page, form } = await openPlanner(context);
        await fillTrip(form, true);
        const result = await send(page, form, true);
        assert.deepEqual(result.request.form, {
          originText: 'Москва', destinationText: 'Стамбул', ...datesAndBudget, stayTypes: ['HOTEL'],
        });
        assert.equal(result.decision.action, 'PROPOSE_SEARCH');
        assert.deepEqual(result.decision.proposal.criteria, expected);
        await persisted(context, page, result, 2, result.request.text);
        manualConversation = result.id;
      } finally {
        await context.close();
      }
    });
    await t.test('свободный запрос распознаёт города; уточнение остаётся в том же диалоге', async () => {
      const context = await browser.newContext({ viewport: { width: 390, height: 844 } });
      try {
        const { page, form } = await openPlanner(context);
        assert.ok(manualConversation);
        const otherGuest = await context.request.get(origin + '/api/v1/conversations/' + manualConversation);
        assert.equal(otherGuest.status(), 404);
        const text = 'Из Москвы в Стамбул, хочу увидеть Айя-Софию';
        await form.getByRole('textbox', { name: 'Описание поездки' }).fill(text);
        const first = await send(page, form, true);
        assert.equal(first.request.text, text);
        assert.equal(first.decision.action, 'CLARIFY');
        assert.equal(first.decision.criteriaDraft.originCityId, expected.originCityId);
        assert.equal(first.decision.criteriaDraft.destinationCityId, expected.destinationCityId);
        assert.ok(first.decision.missingFields.includes('outboundDate') && first.decision.missingFields.includes('budget'));
        await fillTrip(form, false);
        const second = await send(page, form, false);
        assert.equal(second.id, first.id);
        assert.equal(second.decision.action, 'PROPOSE_SEARCH');
        assert.deepEqual(second.decision.proposal.criteria, expected);
        await persisted(context, page, second, 4, text);
      } finally {
        await context.close();
      }
    });
  } finally {
    await browser.close();
  }
});
