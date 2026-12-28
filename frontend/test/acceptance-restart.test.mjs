import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import test from 'node:test';
import { chromium } from 'playwright-core';
import { localOnly, screenshot } from './support/acceptance-browser.mjs';

const origin = process.env.TRIPMIND_TEST_URL;
const stateFile = process.env.TRIPMIND_T18_STATE_FILE;
const api = path => origin + '/api/v1' + path;
const browserOptions = process.env.TRIPMIND_CHROME_PATH
  ? { executablePath: process.env.TRIPMIND_CHROME_PATH } : { channel: 'chrome' };
const normalize = value => value.replace(/\s+/gu, ' ').trim();

test('T18/B3: выход, перезапуск Spring, свежий Chrome, одна поездка и два диалога',
  { skip: !(origin && stateFile) && 'Запустите run-bookmarks-postgres.py --t18' }, async () => {
    const before = JSON.parse(await readFile(stateFile, 'utf8'));
    assert.equal(before.email, 'e2e-traveler@example.test');
    const browser = await chromium.launch(browserOptions);
    try {
      const context = await browser.newContext({ viewport: { width: 1360, height: 900 } });
      const noExternalRequests = await localOnly(context, origin);
      const page = await context.newPage();
      page.setDefaultTimeout(9000);
      const pageErrors = [];
      page.on('pageerror', error => pageErrors.push(error.message));

      await page.goto(origin + '/profile?conversation=' + before.first.conversationId);
      await page.getByText('Войдите, чтобы открыть личный кабинет.', { exact: false }).waitFor();
      assert.equal(await page.getByText(before.first.prompt, { exact: true }).count(), 0);
      assert.equal((await context.request.get(api('/me'))).status(), 401);
      assert.equal((await context.request.get(api('/trips'))).status(), 401);
      await page.getByRole('main').getByRole('link', { name: 'Войти', exact: true }).click();
      await page.getByLabel('Электронная почта').fill(before.email);
      await page.getByLabel('Пароль', { exact: true }).fill(before.password);
      await page.getByRole('button', { name: 'Войти', exact: true }).click();
      const saved = page.getByRole('list', { name: 'Сохранённые поездки' });
      await saved.getByRole('link', { name: 'Дневное возвращение' }).waitFor();
      assert.equal(await saved.getByRole('listitem').count(), 1);
      assert.match(normalize(await saved.innerText()), /1 088,00 USD/u);
      await screenshot(page, 'profile-trips.png');

      const savedAPI = await context.request.get(api('/trips'));
      assert.equal(savedAPI.status(), 200);
      const [trip] = await savedAPI.json();
      assert.equal(trip.id, before.trip.id);
      assert.equal(trip.sourceSearchId, before.first.id);
      assert.equal(trip.sourceOptionId, before.first.options[1].id);

      await page.getByRole('navigation', { name: 'Разделы профиля' }).getByRole('link', { name: 'История диалогов' }).click();
      const history = page.getByRole('list', { name: 'Диалоги по последней активности' });
      const historyLinks = history.getByRole('link');
      await historyLinks.nth(1).waitFor();
      assert.equal(await historyLinks.count(), 2);
      assert.deepEqual(await Promise.all([0, 1].map(async i =>
        new URL(await historyLinks.nth(i).getAttribute('href'), origin).searchParams.get('conversation'))),
      [before.second.id, before.first.conversationId]);
      await screenshot(page, 'profile-history.png');

      const conversation = page.getByTestId('profile-conversation');
      await historyLinks.nth(0).click();
      await conversation.getByText(before.second.text, { exact: true }).waitFor();
      assert.equal(await conversation.getAttribute('data-conversation-id'), before.second.id);

      await page.getByRole('navigation', { name: 'Разделы профиля' }).getByRole('link', { name: 'История диалогов' }).click();
      await historyLinks.nth(1).click();
      await conversation.getByText(before.first.prompt, { exact: true }).waitFor();
      await conversation.getByRole('link', { name: /Открыть подбор от/ }).click();
      await page.waitForURL(origin + '/results/' + before.first.id + '?conversation=' + before.first.conversationId);
      const cards = page.getByTestId('search-option');
      await cards.nth(2).waitFor();
      assert.deepEqual((await cards.locator('.option-price').allTextContents()).map(normalize),
        ['950,00 USD', '1 088,00 USD', '1 134,90 USD']);
      const followup = page.getByRole('region', { name: 'Уточнить поездку' });
      await followup.getByRole('textbox', { name: 'Ваше уточнение' }).fill('А если на день позже?');
      await followup.getByRole('button', { name: 'Отправить уточнение' }).click();
      await followup.getByText('На день позже вылет туда, обратный вылет или обе даты?', { exact: true }).waitFor();

      const states = await Promise.all([before.first.conversationId, before.second.id].map(async id => {
        const response = await context.request.get(api('/conversations/' + id));
        assert.equal(response.status(), 200);
        return response.json();
      }));
      assert.deepEqual(states.map(state => state.messages.length), [4, 2]);
      assert.equal(states[0].messages.at(-2).text, 'А если на день позже?');
      assert.equal(states[1].messages[0].text, before.second.text);
      assert.deepEqual(pageErrors, []);
      noExternalRequests();
    } finally { await browser.close(); }
  });
