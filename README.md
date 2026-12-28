# TripMind

TripMind помогает спланировать поездку в одном чате. Опишите маршрут, даты и бюджет своими словами или заполните форму. Приложение уточнит недостающие условия и рассчитает общую стоимость поездки для всей группы. В сумму входят билеты туда и обратно и проживание за весь период.


## Быстрый запуск

Нужны Docker с Compose 2.24+ и доступ в интернет. Docker соберёт React-клиент и сервер Spring Boot, затем запустит приложение и PostgreSQL.
В корне репозитория создайте два локальных файла.

```bash
touch .env .env.local
chmod 600 .env .env.local
```

Запишите каждую настройку на отдельной строке в формате `ИМЯ=значение`.

| Файл | Переменная | Что указать |
| --- | --- | --- |
| `.env` | `TRIPMIND_DEV_DB_PASSWORD` | Пароль PostgreSQL. Для существующего тома используйте исходный пароль |
| `.env.local` | `GIGACHAT_AUTHORIZATION_KEY` | Ключ авторизации проекта GigaChat Studio без префикса `Basic` |
| `.env.local` | `GEOAPIFY_API_KEY` | Ключ проекта Geoapify для поиска мест и построения маршрутов |
| `.env.local` | `SEARCHAPI_API_KEY` | Ключ SearchAPI для актуальных цен на авиабилеты, отели и апартаменты|


Запустите приложение. После изменения настроек повторите запуск.

```bash
docker compose up -d --build
docker compose ps
```



## Интеграции

Spring Boot обращается к внешним REST API по HTTPS и обрабатывает ответы в формате JSON.

| Сервис | Роль |
| --- | --- |
| GigaChat | Разбирает запрос с учётом переписки и выбирает инструменты через Function Calling |
| SearchAPI | Предоставляет данные Google Flights, Google Hotels и Airbnb |
| Geoapify | Находит интересные места и строит пешеходный маршрут между ними |
| Open-Meteo | Возвращает прогноз погоды на доступные даты |
| Frankfurter | Предоставляет курсы валют для пересчёта стоимости в полном подборе |

## Разработка и проверка

В backend находятся сервер на Java 21 и Spring Boot, адаптеры внешних API и миграции Flyway для PostgreSQL. В frontend находится клиент на React и TypeScript.

Для локальной проверки нужны JDK 21, Maven, Node.js 24+ и pnpm 12.30.1. Из корня проекта выполните:

```bash
mvn -f backend/pom.xml test
cd frontend
pnpm install --frozen-lockfile --ignore-scripts
pnpm run typecheck
pnpm test
```
