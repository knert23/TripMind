import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import test from 'node:test';
import { chromium } from 'playwright-core';

const origin = process.env.TRIPMIND_TEST_URL;
const browserOptions = process.env.TRIPMIND_CHROME_PATH
  ? { executablePath: process.env.TRIPMIND_CHROME_PATH } : { channel: 'chrome' };
const criteria = {
  originCityId: 'RU:MOW', destinationCityId: 'TR:IST', outboundDate: '2027-06-10', returnDate: '2027-06-17',
  adults: 2, budget: { amount: 1200, currency: 'USD' }, stayTypes: ['HOTEL', 'APARTMENT'],
};
const labels = ['Обелиск Константина', 'Голубая мечеть', 'Немецкий фонтан', 'Цистерна Базилика',
  'Айя-София', 'Императорские ворота дворца Топкапы', 'Парк Гюльхане'];
const urlWalk = ({ searchId, optionId }) => '/walk/' + searchId + '/' + optionId;

function session(context) {
  const root = origin + '/api/v1';
  async function post(url, status, data, idempotent = false) {
    const me = await context.request.get(root + '/me');
    assert.ok([200, 401].includes(me.status()));
    const csrf = me.headers()['x-csrf-token'];
    assert.ok(csrf);
    const headers = { 'X-CSRF-Token': csrf, ...(idempotent ? { 'Idempotency-Key': randomUUID() } : {}) };
    const response = await context.request.post(root + url, { data, headers });
    assert.equal(response.status(), status, await response.text());
    return response.json();
  }
  return { root, post };
}

async function seed(context, credentials) {
  const { post, root } = session(context);
  await post('/auth/register', 201, credentials);
  const conversation = await post('/conversations', 201);
  const proposed = await post('/conversations/' + conversation.id + '/messages', 201, {
    text: 'Из Москвы в Стамбул', form: criteria,
  }, true);
  const search = await post('/searches', 202, { mode: 'SEARCH', conversationId: conversation.id,
    proposalMessageId: proposed.assistantMessage.id, criteria }, true);
  for (let i = 0; i < 70; i++) {
    const response = await context.request.get(root + '/searches/' + search.id);
    assert.equal(response.status(), 200);
    const result = await response.json();
    if (result.status === 'COMPLETED') {
      assert.equal(result.options.length, 3);
      return { searchId: search.id, optionId: result.options[1].id };
    }
    assert.ok(['PENDING', 'RUNNING'].includes(result.status), await response.text());
    await new Promise(resolve => setTimeout(resolve, 100));
  }
  assert.fail('Не завершился локальный подбор набора A.');
}

async function assertE1(page) {
  const list = page.getByRole('list', { name: 'Остановки по порядку' });
  const stops = list.getByRole('listitem');
  await stops.nth(6).waitFor();
  assert.equal(await stops.count(), 7);
  assert.deepEqual(await list.locator('strong').allTextContents(), labels);
  const markers = page.getByTestId('walk-map-marker');
  assert.equal(await markers.count(), 7);
  assert.equal(await page.getByTestId('walk-route-segment').count(), 6);
  for (let i = 0; i < 7; i++) {
    assert.equal(await stops.nth(i).getAttribute('data-stop-index'), String(i + 1));
    assert.equal(await markers.nth(i).getAttribute('data-stop-index'), String(i + 1));
    assert.equal(await markers.nth(i).locator('title').textContent(), (i + 1) + '. ' + labels[i]);
  }
  await page.getByText('2,41 км', { exact: true }).waitFor();
  await page.getByText('40 минут пешком', { exact: true }).waitFor();
  await page.getByText('На даты поездки прогноза пока нет.', { exact: true }).waitFor();
  await page.getByRole('link', { name: 'Geoapify' }).waitFor();
  await page.getByRole('link', { name: '© участники OpenStreetMap' }).waitFor();
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth > innerWidth), false);
}

test('T33: настоящая E1, закладка и сохранённая прогулка из профиля',
  { skip: !origin && 'Нужны временные Spring test/PostgreSQL и Vite preview' }, async () => {
    const credentials = { email: 'walk-' + randomUUID() + '@example.test', password: 'walk-local-password-33' };
    const browser = await chromium.launch(browserOptions);
    try {
      const first = await browser.newContext({ viewport: { width: 390, height: 844 } });
      const pair = await seed(first, credentials);
      const page = await first.newPage();
      const requests = [];
      page.on('request', request => requests.push(request.url()));
      await page.goto(origin + '/results/' + pair.searchId);
      const selected = page.locator('#search-option-' + pair.optionId);
      await selected.getByRole('link', { name: 'Открыть прогулку' }).waitFor();
      const created = page.waitForResponse(response => response.url().endsWith('/walks') && response.request().method() === 'POST');
      await selected.getByRole('link', { name: 'Открыть прогулку' }).click();
      await page.waitForURL(origin + urlWalk(pair));
      const response = await created;
      assert.equal(response.status(), 201);
      const walk = await response.json();
      assert.equal(walk.optionId, pair.optionId);
      assert.equal(walk.distanceMeters, 2410);
      assert.equal(walk.walkingSeconds, 2372.87);
      await assertE1(page);
      await page.getByRole('button', { name: /4 Цистерна Базилика/u }).click();
      assert.match(await page.getByTestId('walk-map-marker').nth(3).getAttribute('class'), /-current/u);
      const result = page.getByRole('link', { name: '← К вариантам' });
      assert.equal(await result.getAttribute('href'), '/results/' + pair.searchId + '#search-option-' + pair.optionId);
      await result.click();
      await page.waitForURL(origin + '/results/' + pair.searchId + '#search-option-' + pair.optionId);
      await page.waitForFunction(id => document.activeElement?.id === 'search-option-' + id, pair.optionId);
      assert.equal(await selected.count(), 1);
      assert.deepEqual(requests.filter(request => new URL(request).origin !== origin), []);
      const trip = await session(first).post('/trips', 201, pair);
      assert.deepEqual(trip.walk, walk);
      await first.close();

      const clean = await browser.newContext({ viewport: { width: 390, height: 844 } });
      const savedPage = await clean.newPage();
      await savedPage.goto(origin + '/profile');
      await savedPage.getByText('Войдите, чтобы открыть личный кабинет.', { exact: false }).waitFor();
      await savedPage.getByRole('main').getByRole('link', { name: 'Войти' }).click();
      await savedPage.getByLabel('Электронная почта').fill(credentials.email);
      await savedPage.getByLabel('Пароль', { exact: true }).fill(credentials.password);
      await savedPage.getByRole('button', { name: 'Войти', exact: true }).click();
      await savedPage.getByRole('list', { name: 'Сохранённые поездки' }).getByRole('link', { name: trip.option.title }).click();
      const before = [];
      savedPage.on('request', request => before.push(request));
      await savedPage.getByRole('link', { name: 'Открыть сохранённую прогулку' }).click();
      await assertE1(savedPage);
      assert.equal(new URL(savedPage.url()).searchParams.get('trip'), trip.id);
      assert.equal(before.filter(request => request.method() === 'POST').length, 0);
      assert.ok(before.some(request => request.url().endsWith('/trips/' + trip.id)));
      assert.equal(await savedPage.getByRole('link', { name: '← К вариантам' }).getAttribute('href'),
        '/results/' + pair.searchId + '?trip=' + trip.id + '#search-option-' + pair.optionId);
      await savedPage.getByRole('link', { name: '← К вариантам' }).click();
      await savedPage.waitForURL(origin + '/results/' + pair.searchId + '?trip=' + trip.id + '#search-option-' + pair.optionId);
      await savedPage.waitForFunction(id => document.activeElement?.id === 'search-option-' + id, pair.optionId);
      await savedPage.goBack();
      await savedPage.getByRole('link', { name: '← К сохранённой поездке' }).click();
      await savedPage.getByRole('article', { name: 'Сохранённая поездка' }).waitFor();
    } finally { await browser.close(); }
  });

test('T33: второй город, частичный маршрут и прогноз без подстановки данных Стамбула',
  { skip: !origin && 'Нужен Vite preview' }, async () => {
    const browser = await chromium.launch(browserOptions);
    try {
      const context = await browser.newContext({ viewport: { width: 390, height: 700 } });
      const page = await context.newPage();
      const pair = { searchId: randomUUID(), optionId: randomUUID() };
      const extra = [];
      page.on('request', request => {
        if (new URL(request.url()).origin !== origin) extra.push(request.url());
      });
      await page.route('**/api/v1/me', route => route.fulfill({
        status: 401, headers: { 'X-CSRF-Token': 'walk-test-token' }, json: { code: 'AUTH_REQUIRED', message: 'Войдите' },
      }));
      let degraded = false;
      const stops = [
        { index: 1, placeId: 'ant-gate', name: 'Ворота Адриана', position: [30.7085, 36.8853] },
        { index: 2, placeId: 'ant-park', name: 'Парк Караалиоглу', position: [30.7081, 36.8798] },
      ];
      await page.route('**/api/v1/searches/*/options/*/walks', route => route.fulfill({
        status: 201, json: {
          id: randomUUID(), optionId: pair.optionId,
          stops,
          ...(degraded ? {} : {
            geometry: { type: 'LineString', coordinates: [stops[0].position, [30.7083, 36.883], stops[1].position] },
            distanceMeters: 720, walkingSeconds: 660,
          }),
          warnings: degraded ? [{ code: 'ROUTING_UNAVAILABLE', source: 'ROUTING', message: 'Маршрут недоступен.' }] : [],
          weather: [
            { date: '2027-06-10', minCelsius: 17, maxCelsius: 22, precipitationProbability: 0 },
            { date: '2027-06-11', minCelsius: 18, maxCelsius: 24 },
          ],
        },
      }));
      await page.goto(origin + urlWalk(pair));
      const markers = page.getByTestId('walk-map-marker');
      await markers.nth(1).waitFor();
      assert.deepEqual(await markers.locator('title').allTextContents(), ['1. Ворота Адриана', '2. Парк Караалиоглу']);
      assert.equal(await page.getByTestId('walk-route-segment').count(), 1);
      assert.equal(await page.getByText('0,72 км', { exact: true }).count(), 1);
      assert.equal(await page.getByText('Парк Гюльхане', { exact: true }).count(), 0);
      assert.equal(await page.getByText('2,41 км', { exact: true }).count(), 0);

      degraded = true;
      await page.reload();
      const stopsList = page.getByRole('list', { name: 'Остановки по порядку' });
      await stopsList.getByRole('button', { name: /2 Парк Караалиоглу/u }).waitFor();
      assert.equal(await stopsList.getByRole('listitem').count(), 2);
      assert.equal(await page.getByTestId('walk-route-segment').count(), 0);
      assert.equal(await page.getByText('Маршрут недоступен.', { exact: true }).count(), 1);
      assert.equal(await page.getByText('0,72 км', { exact: true }).count(), 0);
      const forecast = page.getByRole('list', { name: 'Доступные дни прогноза' });
      assert.equal(await forecast.getByRole('listitem').count(), 2);
      assert.match(await forecast.getByRole('listitem').nth(0).innerText(), /Осадки: 0%/u);
      assert.doesNotMatch(await forecast.getByRole('listitem').nth(1).innerText(), /Осадки/u);
      assert.deepEqual(extra, []);
    } finally { await browser.close(); }
  });
