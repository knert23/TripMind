import assert from 'node:assert/strict';
import test from 'node:test';
import { chromium } from 'playwright-core';

// Запускать только в локальном режиме с тестовыми ценами и отключённым SearchAPI.
const url = process.env.TRIPMIND_AGENT_FIXTURE_URL;
test('GigaChat выбирает инструменты, получает результаты и продолжает диалог', {skip:!url}, async () => {
  const browser=await chromium.launch({channel:'chrome'});
  try {
    const page=await browser.newPage({viewport:{width:390,height:844}});
    page.setDefaultTimeout(120000);
    await page.goto(url);
    const editor=page.getByRole('textbox',{name:'Описание поездки'});
    async function turn(text) {
      const events=page.waitForResponse(r=>r.url().includes('/tools/') && r.request().method()==='POST',{timeout:50000});
      const posted=page.waitForResponse(r=>r.url().endsWith('/messages') && r.request().method()==='POST');
      await editor.fill(text);
      await editor.press('Enter');
      const reply=await (await posted).json();
      console.log(reply.action,reply.missingFields);
      const stream=await events;
      assert.equal(stream.status(),200);
      const data=(await stream.text()).split('event: result\ndata: ').at(-1).trim();
      const result=JSON.parse(data);
      console.log(Object.keys(result),result.notice);
      await page.getByRole('button',{name:'Остановить'}).waitFor({state:'hidden'});
      return result;
    }
    const first=await turn('Из Москвы в стамбул на неделю, хочу просто чиллить на пляже');
    assert.deepEqual(first,{});
    const trip=await turn('Найди перелёт и отели с 10 июня 2027, нас двое, тысяч 150 на всё');
    assert.equal(trip.search_flights?.demo,true);
    assert.equal(trip.search_hotels?.demo,true);
    assert.equal(trip.search_apartments,undefined);
    assert.ok(trip.compare_options?.rows.length);
    const walk=await turn('Построй пешеходный маршрут по трём достопримечательностям Стамбула');
    assert.equal(walk.build_route?.stops.length,3);
    assert.ok(walk.build_route?.geometry);
    assert.ok(await page.locator('.agent-card svg').count());
    assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth));
  } finally { await browser.close(); }
});
