# Локальный справочник TripMind: версия 1

Это базовый набор направлений курсового проекта, а не полный каталог.
Сервис загружает `v1.json` из classpath; этот этап не вызывает внешних
источников. Новые направления также могут поступать через динамический
реестр проверенных географических данных (см. ниже). Имена и
псевдонимы — редакционные, идентификатор `страна:город` стабилен для
клиентского выбора и БД. У города хранится центр [долгота, широта] и IANA
timezone. Координаты относятся к городу, а не к аэропорту.

Центры и часовые пояса: [GeoNames: Москва (524901)](https://www.geonames.org/524901/moscow.html),
[Стамбул (745044)](https://www.geonames.org/745044/istanbul.html),
[Анталья (323777)](https://www.geonames.org/323777/antalya.html). GeoNames
публикует данные по [CC BY 4.0](https://www.geonames.org/about.html).

Коды IATA сверяются по [OurAirports](https://ourairports.com/data/) и
[словарю полей](https://ourairports.com/help/data-dictionary.html), группы
приняты из D1: Москва — [SVO](https://ourairports.com/airports/UUEE/),
[DME](https://ourairports.com/airports/UUDD/), [VKO](https://ourairports.com/airports/UUWW/),
[ZIA](https://ourairports.com/airports/UUBW/); Стамбул —
[IST](https://ourairports.com/airports/LTFM/), [SAW](https://ourairports.com/airports/LTFJ/);
Анталья — [AYT](https://ourairports.com/airports/LTAI/). Членство в группе
описывает пригодность аэропорта для направления, не административную границу
и не факт наличия текущего рейса.

Для адаптеров: `PlaceDirectory.route(originId, destinationId)` возвращает
города; для рейсов используются `airportCodes`, для жилья —
`destination.id/name`, для прогулок — `destination.center/timeZone`.
`PlaceDirectory.findByAirport(iata)` используется для часового пояса только
у аэропортов из этого ограниченного набора. Для промежуточных аэропортов
не нужно угадывать пояс по городам отправления/назначения.

## Расширение 22.12.2026

Добавлены Пермь и четыре города Вьетнама. Страна VN требует выбора
конкретного города; справочник не предполагает, что любой из них выбран
пользователем. Перечень пока не охватывает весь мир.

| Город (ID) | Центр и IANA-зона (GeoNames) | Обслуживающий аэропорт (OurAirports) |
|---|---|---|
| Пермь (`RU:PEE`) | [511196](https://www.geonames.org/511196/perm.html) | [PEE/USPP](https://ourairports.com/airports/USPP/) |
| Ханой (`VN:HAN`) | [1581130](https://www.geonames.org/1581130/hanoi.html) | [HAN/VVNB](https://ourairports.com/airports/VVNB/) |
| Хошимин (`VN:SGN`) | [1566083](https://www.geonames.org/1566083/ho-chi-minh-city.html) | [SGN/VVTS](https://ourairports.com/airports/VVTS/) |
| Дананг (`VN:DAD`) | [1583992](https://www.geonames.org/1583992/da-nang.html) | [DAD/VVDN](https://ourairports.com/airports/VVDN/) |
| Нячанг (`VN:NHA`) | [1572151](https://www.geonames.org/1572151/nha-trang.html) | [CXR/VVCR](https://ourairports.com/airports/VVCR/) |

`VN:NHA` — стабильный идентификатор города, не код аэропорта. Для Нячанга
используется обслуживающий его аэропорт Камрань CXR, а не старый аэропорт NHA.
Для Ханоя используется зона Asia/Bangkok по текущей записи GeoNames (UTC+7);
для остальных перечисленных городов Вьетнама — Asia/Ho_Chi_Minh.

Возможное масштабирование: при подготовке сборки импортировать проверенные
GeoNames/OurAirports, связывая открытые гражданские аэропорты с городами,
валидацией координат, зон, алиасов, конфликтов и стабильных ID. Не вносить
в каталог неподтверждённые города или аэропорты из ответа модели.

## Динамический реестр

Статические записи остаются базой для офлайн-примеров и прежних ID. Дополнительные
географические данные должны поступать от проверенного серверного резолвера через
`PlaceDirectory.registerVerified` / `registerCountry`. В профилях dev/test
миграция Flyway V6 добавляет `place_registry` (версионированный JSONB реестра),
используемый при каждом запуске. Ошибки координат, кодов IATA, повтор ID и
пересечение аэропортов не меняют реестр. Страна с пустым списком городов
отличается от неизвестного места; город не выбирается автоматически.
Публикация в памяти происходит только после атомарной записи PostgreSQL.
Для текущего одиночного экземпляра приложения записи сериализованы;
CAS в БД предотвращает потерю данных при конкурентной записи другим экземпляром.
При несовпадении CAS требуется перезагрузка экземпляра. Демо без БД использует
реестр в памяти и не вызывает провайдеров. Публичный GET `/api/v1/places/cities`
возвращает только ID, каноническое имя и ISO-код страны, не исходные сообщения.

## Country-name aliases (not destination/city inventory)

`iso-territory-aliases.tsv`: 529 RU/EN territory-name rows covering 249 ISO codes,
derived from the pinned [Unicode CLDR JSON 48.0.0 Russian territories](https://raw.githubusercontent.com/unicode-org/cldr-json/48.0.0/cldr-json/cldr-localenames-full/main/ru/territories.json)
and [English territories](https://raw.githubusercontent.com/unicode-org/cldr-json/48.0.0/cldr-json/cldr-localenames-full/main/en/territories.json).
Only keys consisting of an ISO 3166 alpha-2 code, optionally with `-alt-short` or
`-alt-variant`, are included; all region/numeric/non-ISO keys are excluded.
Columns: ISO code, language, original CLDR key, territory label. © Unicode, Inc.;
distributed under the Unicode License v3 (see `CLDR-LICENSE.txt`).
Names are identity hints, not evidence of an airport, selectable city, route or
travel eligibility. Ambiguous normalized names are not automatically resolved.

## Same-name sovereign city-state classification

SG, MC and VA are geographical classifications, not a destination inventory and
not airport evidence. Singapore's government describes its city and country as
one place ([Prime Minister's Office, 2024](https://www.pmo.gov.sg/newsroom/dpm-heng-swee-keat-at-the-world-cities-summit-opening-plenary-2024/)).
Monaco has a single commune corresponding to the territory of the state
([Government brochure](https://documents.gouv.mc/www/mwbo/brochure/en/sources/projet/Brochure-MWBO-EN.pdf#page=18));
Vatican City is a sovereign state in the named city territory
([Vatican City State](https://www.vaticanstate.va/en/state-and-government/general-informations/geography.html)).
The resolver still requires independent geocoder coordinates and time zone
and a matching airport-bearing SearchAPI city result. Nearby foreign airports
are not assigned to these states. Other country/city homonyms are not inferred.
