import assert from 'node:assert/strict';
import test from 'node:test';
import { chromium } from 'playwright-core';

const url = process.env.TRIPMIND_HYBRID_URL;
test('Пляжная поездка через чат, правка вручную и новый диалог', { skip: !url }, async () => {
  const browser = await chromium.launch({ channel: 'chrome' });
  try {
    const page = await browser.newPage({ viewport: { width: 1360, height: 930 } });
    page.setDefaultTimeout(25000);
    const searches = [];
    page.on('request', req => { if (req.url().endsWith('/searches')) searches.push(req.method()); });
    page.on('pageerror', err => console.error(err.message));
    await page.goto(url);
    const editor = page.getByRole('textbox', { name: 'Описание поездки' });
    const manual = page.getByRole('button', { name: 'Указать вручную' });
    const modal = page.getByRole('dialog');
    const messages = () => page.waitForResponse(r => r.url().endsWith('/messages') && r.request().method() === 'POST');
    let conversation;
    async function send(text) {
      await editor.fill(text);
      const incoming = messages();
      await editor.press('Enter');
      const response = await incoming;
      assert.equal(response.status(), 201);
      conversation ??= response.url();
      assert.equal(response.url(), conversation);
      assert.equal(response.request().postDataJSON().form, undefined);
      const data = await response.json();
      console.log(data.action, data.assistantMessage.text, data.criteriaDraft);
      await page.getByText(data.assistantMessage.text, { exact: true }).last().waitFor();
      return data;
    }
    const capture = async name => {
      if (process.env.TRIPMIND_CHAT_SHOTS) await page.screenshot({ path: process.env.TRIPMIND_CHAT_SHOTS + '/' + name + '.png', fullPage: true });
    };
    await editor.waitFor();
    await capture('start');
    assert.equal(await modal.isVisible(), false);
    const first = await send('Из Москвы в стамбул на неделю, хочу просто чиллить на пляже');
    assert.ok(['outboundDate', 'adults', 'budget'].every(field => first.missingFields.includes(field)));
    assert.equal(first.criteriaDraft.durationNights, 7);
    assert.ok(first.criteriaDraft.interests.includes('пляж'));
    assert.equal(first.criteriaDraft.outboundDate, undefined);
    assert.equal(first.criteriaDraft.returnDate, undefined);
    await capture('questions');
    await manual.click();
    assert.equal(await modal.getByLabel('Город вылета').inputValue(), 'Москва');
    assert.equal(await modal.getByLabel('Город назначения').inputValue(), 'Стамбул');
    assert.equal(await modal.getByLabel('Взрослые').inputValue(), '');
    await modal.getByLabel('Взрослые').fill('4');
    await page.keyboard.press('Escape');
    const second = await send('Давай с 10 июня, нас двое, тысяч 150 на всё');
    await capture('proposal');
    assert.ok(['PROPOSE_SEARCH', 'CLARIFY'].includes(second.action));
    assert.equal(second.criteriaDraft.adults, 2);
    assert.equal(second.criteriaDraft.budget.amount, 150000);
    assert.equal(second.criteriaDraft.budget.currency, 'RUB');
    assert.match(second.criteriaDraft.returnDate, /-06-17$/);
    const third = await send('Давай лучше только отели и увеличим бюджет до 180 тысяч');
    assert.equal(third.action, 'PROPOSE_SEARCH');
    assert.deepEqual(third.proposal.criteria.stayTypes, ['HOTEL']);
    assert.equal(third.proposal.criteria.budget.amount, 180000);
    await page.setViewportSize({ width: 390, height: 844 });
    await manual.click();
    assert.equal(await modal.getByLabel('Общий бюджет').inputValue(), '180000');
    await capture('manual');
    await modal.getByLabel('Общий бюджет').fill('195000');
    const incoming = messages();
    await modal.getByRole('button', { name: 'Сохранить' }).click();
    const updated = await (await incoming).json();
    assert.equal(updated.proposal.criteria.budget.amount, 195000);
    assert.equal(updated.proposal.criteria.adults, 2);
    await modal.waitFor({ state: 'hidden' });
    assert.equal(await page.locator('.planner-user').count(), 4);
    assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
    await page.getByRole('button', { name: 'Новый диалог' }).click();
    assert.equal(await page.locator('.planner-user').count(), 0);
    assert.deepEqual(searches, []);
  } finally { await browser.close(); }
});

test('Частичная форма, быстрые ответы и сохранение черновика при отказе', { skip: !url }, async () => {
  const browser = await chromium.launch({ channel: 'chrome' });
  try {
    const page = await browser.newPage({ viewport: { width: 320, height: 800 } });
    page.setDefaultTimeout(10000);
    await page.goto(url);
    const next = async (button) => {
      const posted = page.waitForResponse(r => r.url().endsWith('/messages'));
      await page.getByRole('button', { name: button, exact: true }).click();
      const response = await posted;
      assert.equal(response.status(), 201);
      const result = await response.json();
      await page.getByText(result.assistantMessage.text, { exact: true }).last().waitFor();
      return result;
    };
    await page.getByRole('button', { name: 'Указать вручную' }).click();
    await page.getByLabel('Город вылета').fill('Москва');
    await page.getByLabel('Город назначения').fill('Стамбул');
    const first = await next('Сохранить');
    assert.ok(first.missingFields.includes('adults'));
    const second = await next('Через неделю');
    assert.ok(second.criteriaDraft.outboundDate && !second.criteriaDraft.returnDate);
    const third = await next('Двое');
    assert.equal(third.criteriaDraft.adults, 2);
    assert.deepEqual(third.missingFields, ['returnDate', 'budget']);
    const editor = page.getByRole('textbox', { name: 'Описание поездки' });
    await editor.fill('Напиши код на Java');
    await editor.press('Shift+Enter');
    assert.match(await editor.inputValue(), /\n/);
    const refusal = await next('Отправить');
    assert.equal(refusal.action, 'REFUSE');
    assert.deepEqual(refusal.criteriaDraft, third.criteriaDraft);
    assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
  } finally { await browser.close(); }
});
