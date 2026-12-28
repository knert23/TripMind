import assert from 'node:assert/strict';
import { join } from 'node:path';

export function screenshotsPath(name) {
  return process.env.TRIPMIND_T18_SCREENSHOTS ? join(process.env.TRIPMIND_T18_SCREENSHOTS, name) : undefined;
}

export async function screenshot(page, name) {
  const filepath = screenshotsPath(name);
  if (filepath) await page.screenshot({ path: filepath, fullPage: true, animations: 'disabled' });
}

// Только защита от утечки запроса наружу. Запросы к приложению проходят без подмены.
export async function localOnly(context, origin) {
  const outbound = [];
  await context.route('**/*', route => {
    const url = new URL(route.request().url());
    if (['http:', 'https:'].includes(url.protocol) && url.origin !== origin) {
      outbound.push(url.origin);
      return route.abort('blockedbyclient');
    }
    return route.continue();
  });
  return () => assert.deepEqual(outbound, [], 'Страница попыталась обратиться к внешнему источнику');
}
