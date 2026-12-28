"""HTTP-сценарии T07; доступны только через smoke_postgres.py на временной БД."""

from concurrent.futures import ThreadPoolExecutor
import json
import secrets
from threading import Barrier
from uuid import uuid4

from check_identity_http import Browser, me, problem, require, require_profile


FORM = {"originText": "Москва", "destinationText": "Стамбул", "outboundDate": "2027-06-10",
        "returnDate": "2027-06-17", "adults": 2, "budget": {"amount": 1200, "currency": "USD"},
        "stayTypes": ["HOTEL"], "interests": ["история"]}
MSG = {"text": "Из Москвы в Стамбул", "form": FORM}
PRICE = {"status": "COMPLETE", "roundTrip": {"amount": 771, "currency": "USD"},
         "stay": {"amount": 179, "currency": "USD"}, "total": {"amount": 950, "currency": "USD"},
         "exchangeRates": []}


def success(reply, code):
    status, headers, body = reply
    require(status == code, f"conversations: HTTP {status}, ожидался {code}; problem={body.get('code') if isinstance(body, dict) else None}")
    require("no-store" in headers.get("cache-control", ""), "conversations: нет no-store")
    return body


def account(port):
    browser = Browser(port)
    csrf, _ = me(browser)
    credentials = {"email": f"t07-{secrets.token_hex(6)}@example.test", "password": "fictional-demo-identity"}
    profile = require_profile(browser.request("POST", "/auth/register", credentials, csrf), 201)
    return browser, me(browser, profile)[0], credentials, profile


def create(browser, csrf, body=None):
    reply = browser.request("POST", "/conversations", body=body, token=csrf)
    result = success(reply, 201)
    require(set(result) == {"id", "title", "createdAt"} and result["createdAt"].endswith("Z"),
            "Новый диалог содержит неожиданные поля")
    require(reply[1]["location"] == f"/api/v1/conversations/{result['id']}", "Нет Location для нового диалога")
    return result["id"]


def post(browser, conversation, csrf, body, key=None):
    return browser.request("POST", f"/conversations/{conversation}/messages", body, csrf,
                           idempotency_key=key or str(uuid4()))


def detail(browser, conversation):
    return success(browser.request("GET", f"/conversations/{conversation}"), 200)


def start_conversations(port, sql):
    browser, csrf, credentials, profile = account(port)
    stranger, stranger_csrf, _, stranger_profile = account(port)
    a = create(browser, csrf, body={"user_id": stranger_profile["id"]})
    b = create(browser, csrf)
    problem(stranger.request("GET", f"/conversations/{a}"), 404, "NOT_FOUND")
    problem(post(stranger, a, stranger_csrf, {"text": "Чужая попытка"}), 404, "NOT_FOUND")

    guest = Browser(port)
    guest_csrf, _ = me(guest)
    guest_id = create(guest, guest_csrf)
    problem(guest.request("GET", "/conversations"), 401, "AUTH_REQUIRED")
    other_guest = Browser(port)
    other_guest_csrf, _ = me(other_guest)
    other_guest_id = create(other_guest, other_guest_csrf)
    problem(other_guest.request("GET", f"/conversations/{guest_id}"), 404, "NOT_FOUND")

    choices = success(post(guest, guest_id, guest_csrf, {"text": "В Турцию на неделю"}), 201)
    require(choices["action"] == "CLARIFY"
            and [c["id"] for c in choices["cityChoices"][0]["cities"]] == ["TR:IST", "TR:AYT"],
            "Гостю не предложен локальный выбор города")
    choice = {"text": "Стамбул", "cityChoice": {"role": "DESTINATION", "cityId": "TR:IST",
              "assistantMessageId": choices["assistantMessage"]["id"]}}
    problem(post(other_guest, other_guest_id, other_guest_csrf, choice), 404, "NOT_FOUND")
    accepted_city = success(post(guest, guest_id, guest_csrf, choice), 201)
    require(accepted_city["criteriaDraft"]["destinationCityId"] == "TR:IST",
            "Подтверждённый город не сохранён")
    problem(guest.request("GET", f"/conversations/{a}"), 404, "NOT_FOUND")

    problem(browser.request("POST", f"/conversations/{a}/messages", MSG, csrf), 400, "VALIDATION_ERROR")
    problem(post(browser, a, csrf, MSG, "not-a-key"), 400, "VALIDATION_ERROR")
    problem(post(browser, a, csrf, {**MSG, "user_id": stranger_profile["id"]}), 400, "VALIDATION_ERROR")
    problem(post(browser, a, csrf, {**MSG, "form": {**FORM, "returnDate": "2027-06-01"}}), 400, "VALIDATION_ERROR")
    problem(post(browser, a, "invalid-token", MSG), 403, "INVALID_CSRF")
    recorded_b = success(post(browser, b, csrf, {"text": "Напиши программу на Java"}), 201)
    require(recorded_b["action"] == "REFUSE", "Посторонняя тема не отклонена")

    key = str(uuid4())
    proposed = success(post(browser, a, csrf, MSG, key), 201)
    criteria = proposed["proposal"]["criteria"]
    require(proposed["action"] == "PROPOSE_SEARCH" and criteria["originCityId"] == "RU:MOW"
            and criteria["destinationCityId"] == "TR:IST" and "originText" not in criteria
            and proposed["assistantMessage"]["createdAt"].endswith("Z"), "Ручная форма не дала предложение")
    repeated = success(post(browser, a, csrf, {"form": {**FORM, "budget": {"currency": "USD", "amount": 1200.00}},
                                              "text": MSG["text"]}, key), 201)
    require(repeated == proposed, "Семантически тот же JSON не вернул исходный результат")
    problem(post(browser, a, csrf, {**MSG, "text": "Другой запрос"}, key), 409, "IDEMPOTENCY_CONFLICT")
    require(detail(browser, a)["searches"] == [], "Реплика самовольно запустила подбор")

    race_key = str(uuid4())
    ready = Barrier(3, timeout=5)

    def race(body, command_key):
        client = Browser(port, browser.cookie)
        ready.wait()
        return success(post(client, a, csrf, body, command_key), 201)

    with ThreadPoolExecutor(3) as execution:
        same1 = execution.submit(race, {"text": "А если на день позже?"}, race_key)
        same2 = execution.submit(race, {"text": "А если на день позже?"}, race_key)
        distinct = execution.submit(race, {"text": "Продолжим планировать поездку"}, str(uuid4()))
        first, second, third = (f.result() for f in (same1, same2, distinct))
    require(first == second and first["missingFields"] == ["dateToShift"] and
            sorted((first["userMessage"]["sequence"], third["userMessage"]["sequence"])) == [3, 5],
            "Одновременные записи не сохранили целые пары и повтор")

    # Имитация выдачи будущей T08 без провайдеров. Проверяем сохранение подтверждённых данных.
    search_id, option_id = str(uuid4()), str(uuid4())
    criteria_literal = json.dumps(criteria, ensure_ascii=False).replace("'", "''")
    price_literal = json.dumps(PRICE).replace("'", "''")
    sql(f"""
        INSERT INTO search_jobs (id, conversation_id, origin_city_id, destination_city_id, outbound_date,
          return_date, adults, budget_amount, budget_currency, criteria, status, warnings, created_at, finished_at)
          VALUES ('{search_id}', '{a}', 'RU:MOW', 'TR:IST', '2027-06-10', '2027-06-17', 2, 1200, 'USD',
            '{criteria_literal}', 'COMPLETED', '[]', now(), now());
        INSERT INTO search_options (id, search_id, position, title, price_snapshot, total_amount,
          currency, sources, checked_at)
          VALUES ('{option_id}', '{search_id}', 1, 'Искусственный пример', '{price_literal}', 950, 'USD', '[]', now());
    """)
    selected = {"searchId": search_id, "optionId": option_id}
    selection = {"text": "Смотрю этот вариант", "selectedOption": selected}
    problem(post(browser, b, csrf, selection), 404, "NOT_FOUND")

    selected_key = str(uuid4())
    original_reply = success(post(browser, a, csrf, selection, selected_key), 201)
    existing = detail(browser, a)["searches"]
    require(original_reply["userMessage"]["selectedOption"] == selected
            and existing[0]["options"][0]["price"] == PRICE, "Не сохранилась выбранная карточка")
    sql(f"DELETE FROM search_jobs WHERE id = '{search_id}';")
    history = detail(browser, a)
    require(history["searches"] == existing and history["selectedOption"] == selected
            and history["latestSearchId"] == search_id, "Выдача исчезла при очистке временного поиска")
    require(sql("SELECT count(*) FROM saved_trips;") == "0", "История стала зависеть от закладок")
    require([item["id"] for item in success(browser.request("GET", "/conversations"), 200)] == [a, b],
            "Список не упорядочен по последней реплике")
    return credentials, profile, a, b, selection, selected_key, original_reply, history


def after_restart(port, state):
    credentials, profile, a, b, selection, selected_key, original, history = state
    browser = Browser(port)
    guest_csrf, _ = me(browser)
    require(require_profile(browser.request("POST", "/auth/login", credentials, guest_csrf), 200) == profile,
            "Не удалось войти после перезапуска приложения")
    csrf, _ = me(browser, profile)
    result = success(browser.request("GET", "/conversations"), 200)
    require([item["id"] for item in result] == [a, b], "Порядок изменился после перезапуска")
    a_details, b_details = detail(browser, a), detail(browser, b)
    require(a_details == history and [m["sequence"] for m in a_details["messages"]] == list(range(1, 9)),
            "История A или исходный порядок не сохранились")
    require([m["sequence"] for m in b_details["messages"]] == [1, 2]
            and {m["text"] for m in b_details["messages"]}.isdisjoint(m["text"] for m in a_details["messages"]),
            "Переписки смешались")
    require(success(post(browser, a, csrf, selection, selected_key), 201) == original,
            "После перезапуска идемпотентный повтор не совпал")
    historical_followup = success(post(browser, a, csrf, selection), 201)
    require(historical_followup["userMessage"]["sequence"] == 9, "Историческую карточку нельзя открыть снова")
    require(detail(browser, a)["searches"] == history["searches"], "Исторические цены изменились при чтении")
    print("test: T07 история двух диалогов и снимок пережили очистку выдачи и рестарт; параллельные пары, UUID-идемпотентность")
