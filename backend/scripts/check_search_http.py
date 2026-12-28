"""HTTP-проверки T08: только локальные fixture-профили и изолированная PostgreSQL."""

from concurrent.futures import ThreadPoolExecutor
from threading import Barrier
from time import monotonic, sleep
from uuid import uuid4

from check_conversation_http import account, create, detail, post, success
from check_identity_http import Browser, me, problem, require, require_profile


A = {"originCityId": "RU:MOW", "destinationCityId": "TR:IST", "outboundDate": "2027-06-10",
     "returnDate": "2027-06-17", "adults": 2, "budget": {"amount": 1200, "currency": "USD"},
     "stayTypes": ["HOTEL", "APARTMENT"]}


def search_body(conversation, criteria=A):
    return {"mode": "SEARCH", "conversationId": conversation, "criteria": criteria}


def submit(browser, token, body, key=None):
    return browser.request("POST", "/searches", body, token, idempotency_key=key or str(uuid4()))


def begin(browser, token, body, key=None):
    reply = submit(browser, token, body, key)
    accepted = success(reply, 202)
    require(accepted["status"] == "PENDING"
            and accepted["statusUrl"] == f"/api/v1/searches/{accepted['id']}" == reply[1]["location"]
            and accepted["conversationId"] == body["conversationId"],
            "Поиск не вернул корректное подтверждение")
    return accepted


def latest(browser, identifier):
    return success(browser.request("GET", f"/searches/{identifier}"), 200)


def wait_for(browser, identifier, target=None):
    end = monotonic() + 9
    while monotonic() < end:
        result = latest(browser, identifier)
        if result["status"] == target or target is None and result["status"] in {"COMPLETED", "PARTIAL", "FAILED"}:
            return result
        sleep(0.04)
    raise RuntimeError(f"Поиск не достиг {target or 'конечного статуса'}; фактически {result['status']}")


def check_a(port, sql):
    browser, token, _, _ = account(port)
    stranger, stranger_token, _, _ = account(port)
    conversation = create(browser, token)
    validation = (
        {**A, "returnDate": "2027-06-10"}, {**A, "outboundDate": "2027-02-30"},
        {**A, "adults": 0}, {**A, "budget": {"amount": 0, "currency": "USD"}},
        {**A, "budget": {"amount": -5, "currency": "USD"}},
        {**A, "budget": {"amount": "1200", "currency": "USD"}},
        {**A, "user_id": str(uuid4())},
    )
    for invalid in validation:
        problem(submit(browser, token, search_body(conversation, invalid)), 400, "VALIDATION_ERROR")
    problem(browser.request("POST", "/searches", search_body(conversation), token), 400, "VALIDATION_ERROR")
    problem(submit(stranger, stranger_token, search_body(conversation)), 404, "NOT_FOUND")
    problem(submit(browser, "invalid", search_body(conversation)), 403, "INVALID_CSRF")
    require(sql(f"SELECT count(*) FROM search_jobs WHERE conversation_id = '{conversation}';") == "0",
            "Невалидный POST создал задание")

    msg = success(post(browser, conversation, token, {"text": "Из Москвы в Стамбул", "form": A}), 201)
    proposal = msg["assistantMessage"]["id"]
    changed = {"mode": "SEARCH", "conversationId": conversation, "proposalMessageId": proposal,
               "criteria": {**A, "adults": 3}}
    problem(submit(browser, token, changed), 400, "VALIDATION_ERROR")
    body = {**search_body(conversation), "proposalMessageId": proposal}
    key, ready = str(uuid4()), Barrier(2, timeout=5)

    def send():
        client = Browser(port, browser.cookie)
        ready.wait()
        return begin(client, token, body, key)

    with ThreadPoolExecutor(2) as executor:
        one, two = (executor.submit(send) for _ in range(2))
        accepted = one.result()
        require(accepted == two.result(), "Повтор в гонке получил иной ID")
    problem(submit(browser, token, {**body, "criteria": {**A, "budget": {"amount": 1100, "currency": "USD"}}}, key),
            409, "IDEMPOTENCY_CONFLICT")
    require(sql(f"SELECT count(*) FROM search_jobs WHERE conversation_id = '{conversation}';") == "1",
            "Повтор создал второе задание")

    result = wait_for(browser, accepted["id"])
    require(result["status"] == "COMPLETED" and result["warnings"] == [] and result["checkedAt"].endswith("Z"),
            "Набор А не завершён корректно")
    require([item["price"]["total"]["amount"] for item in result["options"]] == [950, 1088, 1134.90]
            and result["options"][0]["inbound"][0]["arrival"] == "2027-06-18T02:55:00"
            and result["options"][1]["inbound"][0]["number"] == "PC 388"
            and result["options"][2]["stay"]["type"] == "APARTMENT",
            "Суммы, жильё или местное время не совпадают с набором A")
    require(any(item == result for item in detail(browser, conversation)["searches"]),
            "Чтение диалога расходится с GET поиска")
    problem(stranger.request("GET", f"/searches/{accepted['id']}"), 404, "NOT_FOUND")
    require(begin(browser, token, body, key) == accepted, "Повтор после завершения вернул иной результат")

    for budget, stays, totals, nearest in (
            (949.99, A["stayTypes"], [], 950), (950, A["stayTypes"], [950], None),
            (1000, ["APARTMENT"], [], 1134.90), (1088, A["stayTypes"], [950, 1088], None),
            (1200, ["HOTEL"], [950, 1088], None), (1200, ["APARTMENT"], [1134.90], None)):
        filtered = begin(browser, token, search_body(conversation,
            {**A, "budget": {"amount": budget, "currency": "USD"}, "stayTypes": stays}))
        final = wait_for(browser, filtered["id"])
        require(final["status"] == "COMPLETED" and
                [entry["price"]["total"]["amount"] for entry in final["options"]] == totals
                and final.get("nearestTotal", {}).get("amount") == nearest,
                f"Неверно отфильтрован набор A: бюджет {budget}, типы {stays}")

    mismatched = begin(browser, token, search_body(conversation, {**A, "adults": 3}))
    unsupported = wait_for(browser, mismatched["id"])
    require(unsupported["status"] == "COMPLETED" and unsupported["options"] == []
            and unsupported["warnings"][0]["code"] == "FIXTURE_NOT_AVAILABLE", "Чужие цены подставлены к другим условиям")
    no_rate = begin(browser, token, search_body(conversation, {**A, "budget": {"amount": 120000, "currency": "RUB"}}))
    partial = wait_for(browser, no_rate["id"])
    require(partial["status"] == "PARTIAL" and partial["warnings"][0]["source"] == "EXCHANGE"
            and all("total" not in card["price"] and card["price"]["originalRoundTrip"]["currency"] == "USD"
                    for card in partial["options"]), "При отсутствии курса подтверждён неподтверждаемый итог")

    guest = Browser(port)
    guest_token, _ = me(guest)
    guest_conversation = create(guest, guest_token)
    guest_search = begin(guest, guest_token, search_body(guest_conversation))
    wait_for(guest, guest_search["id"])
    problem(browser.request("GET", f"/searches/{guest_search['id']}"), 404, "NOT_FOUND")
    refresh = {"mode": "REFRESH_PRICES", "savedTripId": str(uuid4())}
    problem(submit(guest, guest_token, refresh), 401, "AUTH_REQUIRED")
    problem(submit(browser, token, refresh), 404, "NOT_FOUND")
    print("test: T08 набор A, фильтры, оригинальные валюты, права владельца, строгая валидация и гонка idempotency")


def before_crash(port):
    browser, token, credentials, profile = account(port)
    conversation = create(browser, token)
    first = begin(browser, token, search_body(conversation))
    pending = latest(browser, first["id"])
    require(pending["status"] == "PENDING" and pending["options"] == [] and "checkedAt" not in pending,
            "PENDING не виден до получения задания рабочим")
    running = wait_for(browser, first["id"], "RUNNING")
    require(running["options"] == [] and "checkedAt" not in running,
            "RUNNING содержит преждевременно опубликованный результат")
    second = begin(browser, token, search_body(conversation))
    require(latest(browser, second["id"])["status"] == "PENDING", "Нельзя подтвердить PENDING перед остановкой")
    return credentials, profile, conversation, first["id"], second["id"]


def after_crash_and_partial(port, state):
    credentials, profile, conversation, running_id, pending_id = state
    browser = Browser(port)
    csrf, _ = me(browser)
    require(require_profile(browser.request("POST", "/auth/login", credentials, csrf), 200) == profile,
            "Прерванный процесс потерял владельца")
    token, _ = me(browser, profile)
    for identifier in (running_id, pending_id):
        result = latest(browser, identifier)
        require(result["status"] == "FAILED" and result["options"] == []
                and result["warnings"][0]["code"] == "SEARCH_INTERRUPTED", "Рестарт не завершил прерванный статус")
    accepted = begin(browser, token, search_body(conversation))
    partial = wait_for(browser, accepted["id"])
    require(partial["status"] == "PARTIAL" and partial["warnings"][0]["source"] == "APARTMENTS"
            and [card["price"]["total"]["amount"] for card in partial["options"]] == [950, 1088],
            "Частичное падение источника скрыло проверенные отели")
    only_apartment = begin(browser, token, search_body(conversation, {**A, "stayTypes": ["APARTMENT"]}))
    result = wait_for(browser, only_apartment["id"])
    require(result["status"] == "PARTIAL" and len(result["options"]) == 1
            and "stay" not in result["options"][0] and "total" not in result["options"][0]["price"],
            "Частичный ответ заменил квартиру отелем или показал неподтверждённый итог")
    print("test: T08 PENDING и RUNNING наблюдаемы; реальная аварийная остановка; восстановление и PARTIAL")


def check_failure(port):
    browser, token, _, _ = account(port)
    conversation = create(browser, token)
    failed = wait_for(browser, begin(browser, token, search_body(conversation))["id"])
    require(failed["status"] == "FAILED" and failed["options"] == [] and failed["warnings"][0]["source"] == "SEARCH",
            "Полная недоступность источников не дала FAILED")
    print("test: T08 полная недоступность fixture → FAILED")
