import type { Money } from './api';

const localDateFormat = new Intl.DateTimeFormat('ru-RU', { dateStyle: 'long', timeZone: 'UTC' });

export function localDate(value: string) {
  // Календарная дата аэропорта уже задана сервером, не конвертируем местное время в зону браузера.
  return localDateFormat.format(new Date(value.slice(0, 10) + 'T00:00:00Z'));
}

export function priceLabel(price: Money) {
  return new Intl.NumberFormat('ru-RU', { style: 'currency', currency: price.currency, currencyDisplay: 'code' })
    .format(price.amount);
}

const verificationClock = new Intl.DateTimeFormat('ru-RU', {
  dateStyle: 'medium', timeStyle: 'short', timeZone: 'UTC',
});

export function verificationTime(value: string) {
  return verificationClock.format(new Date(value)) + ' UTC';
}
