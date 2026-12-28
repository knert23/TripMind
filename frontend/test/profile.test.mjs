import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import test from 'node:test';
import { chromium } from 'playwright-core';

const origin = process.env.TRIPMIND_TEST_URL;
const criteria = {
  originCityId: 'RU:MOW', destinationCityId: 'TR:IST', outboundDate: '2027-06-10', returnDate: '2027-06-17',
  adults: 2, budget: { amount: 1200, currency: 'USD' }, stayTypes: ['HOTEL', 'APARTMENT'],
};
const browserOptions = process.env.TRIPMIND_CHROME_PATH
  ? { executablePath: process.env.TRIPMIND_CHROME_PATH } : { channel: 'chrome' };

async function seed(context, email, password) {
  const path = url => origin + '/api/v1' + url;
  const headers = async () => {
    const res = await context.request.get(path('/me'));
    assert.ok([200, 401].includes(res.status()));
    const csrf = res.headers()['x-csrf-token'];
    assert.ok(csrf);
    return { 'X-CSRF-Token': csrf };
  };
  async function post(url, status, data, idempotent = false) {
    const token = await headers();
    if (idempotent) token['Idempotency-Key'] = randomUUID();
    const response = await context.request.post(path(url), { data, headers: token });
    assert.equal(response.status(), status, await response.text());
    return response.json();
  }
  await post('/auth/register', 201, { email, password });
  const first = await post('/conversations', 201);
  const firstText = 'Из Москвы в Стамбул, хочу погулять по Старому городу.';
  const reply = await post('/conversations/' + first.id + '/messages', 201, { text: firstText, form: criteria }, true);
  assert.equal(reply.action, 'PROPOSE_SEARCH');
  const offered = reply.proposal.criteria;
  for (const [field, value] of Object.entries(criteria)) {
    if (field === "stayTypes") assert.deepEqual([...offered[field]].sort(), [...value].sort(), field);
    else assert.deepEqual(offered[field], value, field);
  }
  const search = await post('/searches', 202, { mode: 'SEARCH', conversationId: first.id,
    proposalMessageId: reply.assistantMessage.id, criteria: offered }, true);
  let searchResult;
  for (let i = 0; i < 70; i++) {
    const res = await context.request.get(path('/searches/' + search.id));
    assert.equal(res.status(), 200);
    searchResult = await res.json();
    if (!['PENDING', 'RUNNING'].includes(searchResult.status)) break;
    await new Promise(resolve => setTimeout(resolve, 100));
  }
  assert.equal(searchResult?.status, 'COMPLETED');
  assert.equal(searchResult.options.length, 3);
  const option = searchResult.options[1];
  await post('/conversations/' + first.id + '/messages', 201, {
    text: 'Выбираю второй вариант', selectedOption: { searchId: search.id, optionId: option.id },
  }, true);
  const trip = await post('/trips', 201, { searchId: search.id, optionId: option.id });
  const second = await post('/conversations', 201);
  const secondText = 'Интересует Анталья, хочу увидеть старый город.';
  await post('/conversations/' + second.id + '/messages', 201, { text: secondText }, true);
  const before = await Promise.all([first.id, second.id].map(async id => {
    const res = await context.request.get(path('/conversations/' + id));
    assert.equal(res.status(), 200);
    return res.json();
  }));
  return { first, firstText, second, secondText, trip, option, before };
}

test('T16: профиль на PostgreSQL, два диалога, снимок A2, удаление не затрагивает историю',
  { skip: !origin && 'Запустите Spring test с временной PostgreSQL и Vite preview' }, async () => {
    const email = 'profile-' + randomUUID() + '@example.test';
    const password = 'profile-local-password-16';
    const browser = await chromium.launch(browserOptions);
    try {
      const source = await browser.newContext();
      let data;
      try { data = await seed(source, email, password); }
      finally { await source.close(); }

      const context = await browser.newContext({ viewport: { width: 390, height: 844 } });
      const page = await context.newPage();
      page.setDefaultTimeout(8000);
      const errors = [];
      page.on('pageerror', err => errors.push(err.message));
      await page.goto(origin + '/profile?conversation=' + data.first.id);
      await page.getByText('Войдите, чтобы открыть личный кабинет.', { exact: false }).waitFor();
      assert.equal(await page.getByText(data.firstText, { exact: true }).count(), 0);
      await page.getByRole('main').getByRole('link', { name: 'Войти' }).click();
      await page.getByLabel('Электронная почта').fill(email);
      await page.getByLabel('Пароль', { exact: true }).fill(password);
      await page.getByRole('button', { name: 'Войти', exact: true }).click();
      const tripList = page.getByRole('list', { name: 'Сохранённые поездки' });
      await tripList.getByRole('link', { name: data.option.title }).click();
      const saved = page.getByRole('article', { name: 'Сохранённая поездка' });
      await saved.getByText('Итого за группу').waitFor();
      assert.match((await saved.innerText()).replace(/\s+/gu, ' '), /1 088,00 USD/u);
      assert.match(await saved.innerText(), /PC 388/u);
      assert.match(await saved.innerText(), /ibis Istanbul Esenyurt/u);
      assert.equal(new URL(page.url()).searchParams.get('trip'), data.trip.id);

      await saved.getByRole('button', { name: 'Удалить поездку' }).click();
      await saved.getByRole('button', { name: 'Отмена' }).click();
      assert.equal(await saved.getByRole('button', { name: 'Удалить из сохранённых' }).count(), 0);
      await saved.getByRole('link', { name: 'Открыть разговор' }).click();
      const dialogue = page.getByTestId('profile-conversation');
      await dialogue.getByText(data.firstText, { exact: true }).waitFor();
      assert.equal(await dialogue.getAttribute('data-conversation-id'), data.first.id);
      assert.equal(new URL(page.url()).searchParams.get('fromTrip'), data.trip.id);
      await page.reload();
      await dialogue.getByText(data.firstText, { exact: true }).waitFor();

      await page.getByRole('navigation', { name: 'Разделы профиля' }).getByRole('link', { name: 'История диалогов' }).click();
      const history = page.getByRole('list', { name: 'Диалоги по последней активности' });
      const links = history.getByRole('link');
      await links.nth(1).waitFor();
      assert.equal(await links.count(), 2);
      assert.equal(new URL(await links.nth(0).getAttribute('href'), origin).searchParams.get('conversation'), data.second.id);
      await links.nth(1).click();
      await dialogue.getByText(data.firstText, { exact: true }).waitFor();
      assert.equal(await dialogue.getAttribute('data-conversation-id'), data.first.id);

      await page.getByRole('navigation', { name: 'Разделы профиля' }).getByRole('link', { name: 'Мои поездки' }).click();
      await tripList.getByRole('link', { name: data.option.title }).click();
      await saved.getByRole('button', { name: 'Удалить поездку' }).click();
      const deleting = page.waitForResponse(response =>
        new URL(response.url()).pathname === '/api/v1/trips/' + data.trip.id && response.request().method() === 'DELETE');
      await saved.getByRole('button', { name: 'Удалить из сохранённых' }).click();
      assert.equal((await deleting).status(), 204);
      await page.getByText('Сохранённых поездок пока нет.', { exact: false }).waitFor();
      await page.reload();
      await page.getByText('Сохранённых поездок пока нет.', { exact: false }).waitFor();
      await page.getByRole('navigation', { name: 'Разделы профиля' }).getByRole('link', { name: 'История диалогов' }).click();
      await links.nth(1).waitFor();
      assert.equal(await links.count(), 2);
      await links.nth(0).click();
      await dialogue.getByText(data.secondText, { exact: true }).waitFor();
      assert.equal(await dialogue.getByText(data.firstText, { exact: true }).count(), 0);
      assert.deepEqual(await Promise.all([data.first.id, data.second.id].map(async id => {
        const res = await context.request.get(origin + '/api/v1/conversations/' + id);
        assert.equal(res.status(), 200);
        return res.json();
      })), data.before);
      assert.equal(await page.evaluate(() => document.documentElement.scrollWidth > innerWidth), false);
      assert.deepEqual(errors, []);
    } finally { await browser.close(); }
  });
