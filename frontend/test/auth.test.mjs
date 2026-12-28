import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import test from 'node:test';
import { chromium } from 'playwright-core';

const origin = process.env.TRIPMIND_TEST_URL ?? 'http://127.0.0.1:4173';

test('T14: регистрация, восстановление, неверный пароль, выход и истёкшая сессия', async () => {
  const browser = await chromium.launch(process.env.TRIPMIND_CHROME_PATH
    ? { executablePath: process.env.TRIPMIND_CHROME_PATH } : { channel: 'chrome' });
  try {
    const context = await browser.newContext({ viewport: { width: 390, height: 844 } });
    const page = await context.newPage();
    const email = 't14-' + randomUUID() + '@example.test';
    const password = 'local-test-password-14';
    const menu = page.getByRole('navigation', { name: 'Главное меню' });
    const loginLink = () => menu.getByRole('link', { name: 'Войти', exact: true });
    const profileLink = () => menu.getByRole('link', { name: 'Профиль', exact: true });
    const profileEmail = () => page.getByText(email, { exact: true });
    const errors = [];
    const remoteRequests = [];
    page.on('pageerror', error => errors.push(error.message));
    page.on('request', request => {
      if (/^https?:/.test(request.url()) && new URL(request.url()).origin !== origin) remoteRequests.push(request.url());
    });
    const fill = async (passwordValue) => {
      await page.getByLabel('Электронная почта').fill(email);
      await page.getByLabel('Пароль', { exact: true }).fill(passwordValue);
    };
    const receipt = (path, method) => page.waitForResponse(response =>
      response.url() === origin + '/api/v1' + path && response.request().method() === method);

    await page.goto(origin + '/');
    await loginLink().click();
    await page.getByRole('button', { name: 'Нет аккаунта? Зарегистрироваться', exact: true }).click();
    await fill(password);
    const registered = receipt('/auth/register', 'POST');
    await page.getByRole('button', { name: 'Создать аккаунт', exact: true }).click();
    assert.equal((await registered).status(), 201);
    await page.waitForURL(origin + '/profile');
    await profileEmail().waitFor();
    await profileLink().waitFor();
    const reloaded = receipt('/me', 'GET');
    await page.reload();
    assert.equal((await reloaded).status(), 200);
    await profileEmail().waitFor();
    await profileLink().waitFor();

    // Создаём предыдущую запись профиля, чтобы проверить Back после выхода.
    await page.getByRole('link', { name: '← К планированию', exact: true }).click();
    await profileLink().click();
    const left = receipt('/auth/logout', 'POST');
    await page.getByRole('button', { name: 'Выйти', exact: true }).click();
    assert.equal((await left).status(), 204);
    await page.waitForURL(origin + '/login');
    await loginLink().waitFor();
    await page.goBack();
    await page.goBack();
    await page.waitForURL(origin + '/profile');
    assert.equal(await profileEmail().count(), 0);
    await page.goto(origin + '/profile');
    await page.getByText('Войдите, чтобы открыть личный кабинет.', { exact: false }).waitFor();
    assert.equal(await profileEmail().count(), 0);

    await page.goto(origin + '/results');
    await page.getByTestId('demo-option').nth(2).waitFor();
    await loginLink().click();
    await fill('not-the-right-password');
    const wrong = receipt('/auth/login', 'POST');
    await page.getByRole('button', { name: 'Войти', exact: true }).click();
    assert.equal((await wrong).status(), 401);
    await page.getByRole('alert').waitFor();
    assert.equal(await page.getByLabel('Электронная почта').inputValue(), email);
    assert.equal(await page.getByLabel('Пароль', { exact: true }).inputValue(), '');
    await page.getByRole('link', { name: 'К подбору', exact: false }).click();
    await page.waitForURL(origin + '/results');
    await page.getByTestId('demo-option').nth(2).waitFor();

    await loginLink().click();
    await fill(password);
    const loggedIn = receipt('/auth/login', 'POST');
    await page.getByRole('button', { name: 'Войти', exact: true }).click();
    assert.equal((await loggedIn).status(), 200);
    await page.waitForURL(origin + '/results');
    await profileLink().click();
    await profileEmail().waitFor();

    // Потеря backend-сессии: запрос /me реально возвращает 401; профиль скрывается без перезагрузки.
    await context.clearCookies();
    const expired = receipt('/me', 'GET');
    await page.evaluate(() => window.dispatchEvent(new Event('focus')));
    assert.equal((await expired).status(), 401);
    await loginLink().waitFor();
    assert.equal(await profileEmail().count(), 0);
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth > innerWidth), false);
    assert.deepEqual(errors, []);
    assert.deepEqual(remoteRequests, []);
  } finally {
    await browser.close();
  }
});
