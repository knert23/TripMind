import assert from 'node:assert/strict';
import test from 'node:test';
import { chromium } from 'playwright-core';

const origin = process.env.TRIPMIND_TEST_URL ?? 'http://127.0.0.1:4173';
const routes = [
  ['/', 'Куда поедем?'],
  ['/results', 'Варианты поездки'],
  ['/walk', 'Прогулка'],
  ['/login', 'Войти'],
  ['/profile', 'Профиль'],
];

test('все 5 страниц загружаются по прямой ссылке и после перезагрузки', async t => {
  const browser = await chromium.launch({
    channel: 'chrome',
    ...(process.env.TRIPMIND_CHROME_PATH
      ? { executablePath: process.env.TRIPMIND_CHROME_PATH, channel: undefined }
      : {}),
  });
  try {
    const page = await browser.newPage({ viewport: { width: 390, height: 844 } });
    const errors = [];
    const origins = new Set();
    page.on('pageerror', error => errors.push(error.message));
    page.on('request', request => {
      const target = new URL(request.url());
      if (target.protocol === 'https:' || target.protocol === 'http:') origins.add(target.origin);
    });
    for (const [path, name] of routes) {
      await t.test(path, async () => {
        for (const visit of [
          () => page.goto(origin + path),
          () => page.reload(),
        ]) {
          const data = path === '/results' ? page.waitForResponse(origin + '/api/v1/demo/options') : undefined;
          assert.equal((await visit())?.status(), 200);
          await page.getByRole('heading', { name, exact: true }).waitFor();
          if (data) {
            const response = await data;
            assert.equal(response.status(), 200);
            const body = await response.json();
            assert.equal(body.options.length, 3);
            assert.deepEqual(body.options.map(option => option.price.total), [950, 1088, 1134.9]);
            await page.getByTestId('demo-option').nth(2).waitFor();
            assert.equal(await page.getByTestId('demo-option').count(), 3);
          }
          assert.equal(await page.getByRole('link', { name: 'Открыть демоподбор' }).count(), 0);
          assert.equal(await page.getByText('TripMind · Демоверсия планировщика путешествий', { exact: true }).count(), 0);
          assert.equal(await page.evaluate(() => document.documentElement.scrollWidth > innerWidth), false);
        }
      });
    }
    assert.deepEqual(errors, []);
    assert.deepEqual([...origins], [origin]);
  } finally {
    await browser.close();
  }
});
