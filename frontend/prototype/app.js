'use strict';

const $ = (selector) => document.querySelector(selector);
const paths = {
  arrow: 'M4 12h16m-7-7 7 7-7 7',
  back: 'M20 12H4m7-7-7 7 7 7',
  x: 'M6 6l12 12M18 6 6 18',
  bookmark: 'M6 3h12q1 0 1 1v17l-7-4.5L5 21V4q0-1 1-1z',
  help: 'M22 12a10 10 0 1 1-20 0 10 10 0 0 1 20 0M9.1 9a3 3 0 1 1 4.5 2.6Q12 12.5 12 14M12 17h.01',
  info: 'M22 12a10 10 0 1 1-20 0 10 10 0 0 1 20 0M12 11v5M12 7.5h.01',
  down: 'M6 9l6 6 6-6',
  people: 'M15 20v-1c0-6-13-6-13 0v1M12 8a3.5 3.5 0 1 1-7 0 3.5 3.5 0 0 1 7 0M16 5q5 3 0 6M18 15q4 1 4 5',
  calendar: 'M5 5h14q2 0 2 2v12q0 2-2 2H5q-2 0-2-2V7q0-2 2-2ZM7 3v4m10-4v4M3 10h18M7 14h.4M12 14h.4M17 14h.4M7 17.5h.4M12 17.5h.4',
  wallet: 'M20 8V6q0-2-2-2H5Q2 4 2 6.5T5 9h15q2 0 2 2v7q0 2-2 2H5q-3 0-3-3V6m20 6h-5q-3 2.5 0 5h5m-4-2.5h.1',
  spark: 'M10 4C11.4 11 12.5 11.5 19 13C12.5 14.5 11.4 15 10 22C8.6 15 7.5 14.5 1 13C7.5 11.5 8.6 11 10 4ZM19 1v6m-3-3h6',
  bed: 'M3 18V7q0-2 2-2h14q2 0 2 2v11M2 20v-6q0-2 2-2h16q2 0 2 2v6M2 17h20M7 12V9h10v3M12 9v3',
  home: 'M3 10l9-8 9 8v9q0 2-2 2h-5v-7h-4v7H5q-2 0-2-2z',
  map: 'M2 5l7-3 6 3 7-3v17l-7 3-6-3-7 3zM9 2v17m6-14v17',
  plane: 'M10 15 5 12 2 14l6 5 2 3 2-2-1-3 5-5 5 6 1-3-3-7c5-6 2-8-3-4l-5 5-8-3-1 2 7 5z',
  check: 'M4 13l5 5L21 6',
  edit: 'M4 16 17 3l4 4L8 20l-5 1zM14 6l4 4'
};
function icon(name) {
  return `<svg aria-hidden="true" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.85" stroke-linecap="round" stroke-linejoin="round"><path d="${paths[name]}"/></svg>`;
}
document.querySelectorAll('[data-icon]').forEach(el => el.outerHTML = icon(el.dataset.icon));

const initialPrompt = $('#prompt').value;
const demo = {start: '2027-06-10', end: '2027-06-17', guests: 2};
const search = {...demo, budget: 1200, stay: 'all'};
const editor = $('#editor');
let example = window.offlineExample;
let saved = new Set();
let noticeTimeout;
const storageKey = 'tripmind.demo.saved.v1';
try {
  const ids = JSON.parse(localStorage.getItem(storageKey) || '[]');
  saved = new Set(example.options.filter(o => ids.includes(o.id)).map(o => o.id));
} catch { /* При запрете хранилища сохранение работает до закрытия вкладки. */ }

function money(value) {
  return value.toLocaleString('ru-RU', {minimumFractionDigits: Number.isInteger(value) ? 0 : 2, maximumFractionDigits: 2}) + ' $';
}
function dateLabel(iso) {
  // Полночь UTC без явного часового пояса может сдвинуть дату у пользователя.
  return new Date(iso.slice(0,10) + 'T00:00:00Z').toLocaleDateString('ru-RU', {day: 'numeric', month: 'long', timeZone: 'UTC'});
}
function fields() {
  const {start, end, guests, budget} = search;
  const first = start.slice(0,7) === end.slice(0,7) ? Number(start.slice(-2)) : dateLabel(start);
  const years = start.slice(0,4) === end.slice(0,4);
  $('#datesLabel').textContent = first + (years ? ' – ' : ' ' + start.slice(0,4) + ' – ') + dateLabel(end) + ' ' + end.slice(0,4);
  $('#peopleLabel').textContent = guests === 1 ? '1 взрослый' : guests + ' взрослых';
  $('#budgetLabel').textContent = 'До ' + money(budget);
  document.querySelectorAll('[data-stay]').forEach(b => b.setAttribute('aria-pressed', String(b.dataset.stay === search.stay)));
  $('#counter').hidden = !saved.size;
  $('#counter').textContent = saved.size;
}
function notify(text) {
  clearTimeout(noticeTimeout);
  $('#notice').textContent = text;
  $('#notice').hidden = false;
  noticeTimeout = setTimeout(() => $('#notice').hidden = true, 3000);
}
function modal(title, body, submitText, action) {
  editor.innerHTML = `<form><div class="dialogHead"><h2 id="dialogTitle">${title}</h2>
    <button type="button" data-do="dismiss" aria-label="Закрыть">${icon('x')}</button></div>
    ${body}<button type="submit" class="primary">${submitText}</button></form>`;
  editor.querySelector('form').onsubmit = e => {
    e.preventDefault();
    const values = new FormData(e.currentTarget);
    editor.close();
    if (action) action(values);
    fields();
  };
  editor.showModal();
  editor.querySelector('input')?.focus();
}
function edit(kind) {
  if (kind === 'budget') {
    modal('Бюджет на всех', `<label>Сумма в долларах США<input type="number" name="budget" value="${search.budget}" min="1" max="999999" step="0.01" required></label>
      <p>Учитываем билеты туда и обратно и жильё за весь срок. Питание, трансфер и входные билеты оплачиваются отдельно.</p>`, 'Применить', data => {
      search.budget = Number(data.get('budget'));
      if (location.hash === '#results') render();
    });
  } else if (kind === 'dates') {
    modal('Даты поездки', `<label>Заезд<input type="date" name="start" value="${search.start}" min="2026-12-21" max="2030-12-30" required></label>
      <label>Выезд<input type="date" name="end" value="${search.end}" min="2026-12-22" max="2030-12-31" required></label>
      <p>В демоверсии цены есть только на 10–17 июня 2027 года.</p>`, 'Применить', data => {
      search.start = data.get('start');
      search.end = data.get('end');
    });
    const check = () => {
      const {start, end} = editor.querySelector('form').elements;
      end.setCustomValidity(end.value <= start.value ? 'Выезд должен быть позже заезда' : '');
    };
    editor.querySelector('form').oninput = check;
  } else if (kind === 'people') {
    modal('Путешественники', `<label>Взрослые<input type="number" name="guests" min="1" max="9" value="${search.guests}" required></label>
      <p>Для примера подобраны рейсы и жильё на двоих.</p>`, 'Применить', data => search.guests = Number(data.get('guests')));
  } else if (kind === 'help') {
    modal('Как это работает', `<p>Опишите поездку, укажите даты, число взрослых и общий бюджет. Сравните найденные варианты и сохраните понравившиеся.</p>
      <p>Сейчас доступен один пример из теста API. Попробуйте изменить бюджет или тип жилья. Свободный текст пока не анализируется. Сохранённые планы остаются в этом браузере.</p>`, 'Понятно');
  }
}

$('#planner').onsubmit = e => {
  e.preventDefault();
  // Не приписываем тестовые цены произвольным направлениям, датам или числу гостей.
  if ($('#prompt').value.trim() !== initialPrompt || Object.keys(demo).some(k => demo[k] !== search[k])) {
    modal('Открыть пример?', '<p>В прототипе есть поездка из Москвы в Стамбул на двоих, 10–17 июня 2027 года. Новый запрос пока не отправляется в сервисы.</p><p>Можно вернуть пример, сохранив выбранные бюджет и тип жилья.</p>', 'Вернуть пример и посмотреть', () => {
      Object.assign(search, demo);
      $('#prompt').value = initialPrompt;
      location.hash = 'results';
    });
    return;
  }
  location.hash = 'results';
};
function leg(flight) {
  const next = flight.departure.slice(0,10) !== flight.arrival.slice(0,10);
  return `<div class="leg"><span>${dateLabel(flight.departure)} · ${flight.number}</span>
    <strong>${flight.from} ${flight.departure.slice(11,16)} → ${flight.to} ${flight.arrival.slice(11,16)}</strong>
    ${next ? `<small>Прилёт ${dateLabel(flight.arrival)}</small>` : ''}</div>`;
}
function saveButton(option) {
  const active = saved.has(option.id);
  return `<button class="save" data-save="${option.id}" aria-pressed="${active}" aria-label="${active ? 'Убрать из моих поездок' : 'Сохранить'} — ${option.title}" title="${active ? 'Убрать из моих поездок' : 'Сохранить'}">${icon('bookmark')}</button>`;
}
function card(option) {
  const {price, stay} = option;
  return `<article>
    <div class="cardTop"><h2>${option.title}</h2>${saveButton(option)}</div>
    <div class="price">${money(price.total)}</div><p>Перелёт и 7 ночей на двоих</p>
    <div class="detail">${icon('plane')}Прямые рейсы <strong>${money(price.roundTrip)}</strong></div>
    ${leg(option.outbound)}${leg(option.inbound)}
    <div class="detail">${icon(stay.type === 'hotel' ? 'bed' : 'home')}${stay.type === 'hotel' ? 'Отель' : 'Квартира'}<strong>${money(price.stay)}</strong></div>
    <div class="stay">${stay.name}</div><p>${stay.source} · ★ ${stay.rating.replace('.',',')} из 5</p>
    <div class="cardActions"><button class="secondary" data-route="${option.id}">${icon('map')}Маршрут прогулки</button></div>
  </article>`;
}
function back(hash, text) {
  return `<a class="back" href="#${hash}">${icon('back')}${text}</a>`;
}
function listing(isSaved) {
  const list = example.options.filter(o => isSaved ? saved.has(o.id) :
    (search.stay === 'all' || o.stay.type === search.stay) && o.price.total <= search.budget);
  const head = isSaved ? 'Мои поездки' : 'Москва → Стамбул';
  const action = isSaved ? '' : `<button class="secondary" data-do="budget">До ${money(search.budget)} ${icon('edit')}</button>`;
  const empty = isSaved ? 'Пока нет сохранённых поездок. Нажмите на закладку у понравившегося варианта.' :
    'Для выбранного жилья нет вариантов в пределах бюджета. Попробуйте изменить сумму или тип жилья.';
  $(isSaved ? '#saved' : '#results').innerHTML = `
    ${back('search', isSaved ? 'К планированию' : 'Изменить запрос')}
    <div class="sectionHead"><h1>${head}</h1>${action}</div>
    ${list.length ? `<p class="sub">${isSaved ? 'Москва → Стамбул · ' : ''}10–17 июня 2027 · 2 взрослых · 7 ночей</p>
    <div class="cards">${list.map(card).join('')}</div>
    <p class="note">Время местное. В сумму входят только билеты туда и обратно и проживание. Перед покупкой проверьте цены у поставщика.</p>` :
    `<div class="empty"><p>${empty}</p><a class="primary" href="#search">К планированию ${icon('arrow')}</a></div>`}`;
}
const points = [
  ['Обелиск Константина', 'Начало прогулки'], ['Голубая мечеть', '260 м · 4 мин'],
  ['Немецкий фонтан', '305 м · 5 мин'], ['Цистерна Базилика', '394 м · 6 мин'],
  ['Айя-София', '291 м · 5 мин'], ['Императорские ворота Топкапы', '481 м · 8 мин'],
  ['Парк Гюльхане', '676 м · 12 мин']
];
function route() {
  const [, id, source] = location.hash.split('/');
  const option = example.options.find(o => o.id === id) || example.options[0];
  const fromSaved = source === 'saved';
  $('#route').innerHTML = `
    ${back(fromSaved ? 'saved' : 'results', fromSaved ? 'Мои поездки' : 'К вариантам')}
    <div class="sectionHead"><h1>Прогулка по Стамбулу</h1>${saveButton(option)}</div>
    <p class="sub">${option.title} · ${money(option.price.total)} за перелёт и жильё</p>
    <div class="walk">
      <div><h2>Старый город</h2><p>7 мест · 2,41 км · 40 минут пешком</p>
      <ol>${points.map(([name, leg]) => `<li><strong>${name}</strong><span>${leg}</span></li>`).join('')}</ol>
      <p class="note">Время указано без осмотра и дороги от жилья. Перед посещением проверьте часы работы.</p></div>
      <figure><img src="assets/walk.svg" alt="Путь от Обелиска Константина до парка Гюльхане с остановками по списку">
      <figcaption><a href="https://www.geoapify.com/">Powered by Geoapify</a> · <a href="https://openfreemap.org/">OpenFreeMap</a> · <a href="https://openmaptiles.org/">© OpenMapTiles</a> · <a href="https://www.openstreetmap.org/copyright">© OpenStreetMap contributors</a></figcaption></figure>
    </div>`;
}
function render() {
  let name = location.hash.slice(1).split('/')[0];
  if (!['results','route','saved'].includes(name)) name = 'search';
  document.querySelectorAll('.view').forEach(view => view.hidden = view.id !== name);
  $('#planLink').classList.toggle('active', name !== 'saved');
  $('#savedLink').classList.toggle('active', name === 'saved');
  if (name === 'results' || name === 'saved') listing(name === 'saved');
  if (name === 'route') route();
  fields();
  document.title = 'TripMind · ' + $('#' + name + ' h1').textContent;
}
document.addEventListener('click', e => {
  const button = e.target.closest('button');
  if (!button) return;
  const {stay, save, route, do: action} = button.dataset;
  if (stay) { search.stay = stay; fields(); }
  if (route) location.hash = 'route/' + route + '/' + (location.hash === '#saved' ? 'saved' : 'results');
  if (save) {
    const add = !saved.has(save);
    if (add) saved.add(save); else saved.delete(save);
    let message = add ? 'Поездка сохранена' : 'Поездка удалена из сохранённых';
    try { localStorage.setItem(storageKey, JSON.stringify([...saved])); }
    catch { message += ' до закрытия вкладки'; }
    render();
    document.querySelector(`.view:not([hidden]) [data-save="${save}"]`)?.focus({preventScroll: true});
    notify(message);
  }
  if (action === 'dismiss') editor.close();
  else if (action === 'clear') { $('#prompt').value = ''; $('#prompt').focus(); }
  else if (action) edit(action);
});
editor.addEventListener('click', e => { if (e.target === editor) editor.close(); });
window.addEventListener('hashchange', () => {
  $('#notice').hidden = true;
  render();
  window.scrollTo(0, 0);
});
render();

// При открытии с диска браузер запрещает fetch к соседним файлам. Там
// используем сохранённый ответ. При запуске через Spring проверяем сам REST.
if (['http:', 'https:'].includes(location.protocol)) {
  fetch('/api/v1/demo/options').then(response => {
    if (!response.ok) throw new Error('Демо недоступно');
    return response.json();
  }).then(data => { example = data; render(); })
    .catch(() => notify('Сервер недоступен. Загружена локальная копия примера.'));
}
