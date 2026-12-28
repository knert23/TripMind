"""CRUD и обновление цен закладок T09; запуск только на временной PostgreSQL."""

from concurrent.futures import ThreadPoolExecutor
import json
from threading import Barrier
from uuid import uuid4

from check_conversation_http import account, create, detail, post, success
from check_identity_http import Browser, me, problem, require, require_profile
from check_search_http import A, begin, latest, search_body, submit, wait_for


def literal(value):
    return "'" + json.dumps(value, ensure_ascii=False).replace("'", "''") + "'::jsonb"


def check_trips(port, sql):
    owner, csrf, credentials, profile = account(port)
    other, other_csrf, _, other_profile = account(port)
    guest = Browser(port)
    guest_csrf, _ = me(guest)
    conversation = create(owner, csrf)
    history = success(post(owner, conversation, csrf, {"text": "Из Москвы в Стамбул", "form": A}), 201)
    require(success(owner.request("GET", "/trips"), 200) == [], "У нового владельца не пустой список")
    problem(guest.request("GET", "/trips"), 401, "AUTH_REQUIRED")

    key = str(uuid4())
    search = begin(owner, csrf, search_body(conversation), key)
    first = wait_for(owner, search["id"])
    require(first["status"] == "COMPLETED", "Для T09 не получены карточки A")
    original_a1, original_a2 = first["options"][:2]
    pair1 = {"searchId": first["id"], "optionId": original_a1["id"]}
    pair2 = {"searchId": first["id"], "optionId": original_a2["id"]}

    # У исходного ответа и следующей fixture-выдачи намеренно разные цены.
    # Никаких живых тарифов или сервисов не используется.
    price = {**original_a1["price"], "total": {"amount": 960, "currency": "USD"},
             "stay": {"amount": 189, "currency": "USD"},
             "originalStay": {"amount": 157.5, "currency": "EUR"},
             "exchangeRates": [{"from": "EUR", "to": "USD", "rate": 1.2, "on": "2026-12-20"}]}
    sources = ["Google Flights", "Google Hotels", "Google Flights", "https://example.test/private", "debug-not-a-source"]
    stop = {"index": 1, "placeId": "tripmind-test-stop", "name": "Тестовая остановка", "position": [28.9784, 41.0082]}
    line = {"type": "LineString", "coordinates": [[28.9784, 41.0082], [28.9785, 41.0083]]}
    walk_id = str(uuid4())
    sql(f"""
        UPDATE search_options SET price_snapshot={literal(price)}, total_amount=960, sources={literal(sources)}
        WHERE id='{pair1['optionId']}';
        INSERT INTO walks (id, option_id, stops, distance_meters, walking_seconds, geometry, weather, warnings)
        VALUES ('{walk_id}', '{pair1['optionId']}', {literal([stop])}, 1200, 900, {literal(line)}, '[]', '[]');
    """)
    expected_source_names = ["Google Flights", "Google Hotels"]
    selected_option = latest(owner, first["id"])["options"][0]
    require(selected_option["sources"] == expected_source_names, "Источники не очищены либо не отображаются в поиске")
    selection = {"text": "Выбираю первый вариант", "selectedOption": pair1}
    success(post(owner, conversation, csrf, selection), 201)
    pre_save = detail(owner, conversation)

    problem(guest.request("POST", "/trips", pair1, guest_csrf), 401, "AUTH_REQUIRED")
    problem(other.request("POST", "/trips", pair1, other_csrf), 404, "NOT_FOUND")
    problem(owner.request("POST", "/trips", {**pair1, "user_id": other_profile["id"]}, csrf), 400, "VALIDATION_ERROR")
    problem(owner.request("POST", "/trips", pair1), 403, "INVALID_CSRF")

    ready = Barrier(2, timeout=5)

    def save():
        browser = Browser(port, owner.cookie)
        ready.wait()
        reply = browser.request("POST", "/trips", pair1, csrf)
        status = reply[0]
        return status, reply[1], success(reply, status)

    with ThreadPoolExecutor(2) as pool:
        one, two = (pool.submit(save) for _ in range(2))
        attempted = sorted((one.result(), two.result()), key=lambda item: item[0])
    require([item[0] for item in attempted] == [200, 201] and attempted[0][2] == attempted[1][2],
            "Два повтора создали лишнюю закладку или потеряли результат")
    saved1 = attempted[1][2]
    require(attempted[1][1]["location"] == f"/api/v1/trips/{saved1['id']}", "Нет Location новой закладки")
    require(saved1["criteria"] == first["criteria"] and saved1["option"] == selected_option
            and saved1["option"]["price"] == price and saved1["option"]["checkedAt"] == selected_option["checkedAt"]
            and saved1["conversationUrl"] == f"/api/v1/conversations/{conversation}"
            and saved1["sourceSearchId"] == first["id"] and saved1["sourceOptionId"] == pair1["optionId"]
            and saved1["savedAt"].endswith("Z"), "Закладка не содержит точный независимый снимок")
    require(saved1["walk"] == {"id": walk_id, "optionId": pair1["optionId"], "stops": [stop],
                               "distanceMeters": 1200, "walkingSeconds": 900, "geometry": line,
                               "weather": [], "warnings": []}, "Прогулка не скопирована целиком")

    saved2 = success(owner.request("POST", "/trips", pair2, csrf), 201)
    require(saved2["conversationId"] == conversation and saved2["option"] == original_a2 and "walk" not in saved2,
            "Второй вариант из диалога не сохранился независимо")
    require(success(owner.request("GET", "/trips"), 200) == [saved2, saved1], "Неверный список закладок владельца")
    require(success(other.request("GET", "/trips"), 200) == [], "Чужие закладки попали в список")
    path1, path2 = f"/trips/{saved1['id']}", f"/trips/{saved2['id']}"
    problem(other.request("GET", path1), 404, "NOT_FOUND")
    problem(other.request("DELETE", path1, token=other_csrf), 404, "NOT_FOUND")
    problem(guest.request("GET", path1), 401, "AUTH_REQUIRED")
    problem(owner.request("POST", "/trips", {**pair1, "searchId": str(uuid4())}, csrf), 404, "NOT_FOUND")

    refresh = {"mode": "REFRESH_PRICES", "savedTripId": saved1["id"]}
    problem(submit(other, other_csrf, refresh, key), 404, "NOT_FOUND")
    problem(submit(guest, guest_csrf, refresh, key), 401, "AUTH_REQUIRED")
    response = success(submit(owner, csrf, refresh, key), 202)
    priced = wait_for(owner, response["id"])
    require(priced["sourceTripId"] == saved1["id"] and priced["conversationId"] == conversation
            and priced["criteria"] == saved1["criteria"] and priced["id"] != saved1["sourceSearchId"]
            and priced["options"][0]["price"]["total"]["amount"] == 950,
            "Обновление не создало отдельный подбор по снимку")
    require(success(submit(owner, csrf, refresh, key), 202) == response,
            "Идемпотентность обновления перепуталась с поиском или создала дубль")
    require(success(owner.request("GET", path1), 200) == saved1, "Обновление перезаписало исходные цены")

    sql(f"DELETE FROM search_jobs WHERE id='{first['id']}';")
    require(success(owner.request("GET", path1), 200) == saved1
            and success(owner.request("GET", path2), 200) == saved2, "Очистка подбора изменила закладку")
    require(success(owner.request("POST", "/trips", pair1, csrf), 200) == saved1,
            "Повтор после очистки не вернул исходную закладку")
    old_detail = detail(owner, conversation)
    require(old_detail["messages"] == pre_save["messages"] and old_detail["messages"][1] == history["assistantMessage"],
            "Переписка меняется при сохранении или обновлении")
    gone = success(owner.request("DELETE", path1, token=csrf), 204)
    require(gone is None and success(owner.request("GET", "/trips"), 200) == [saved2]
            and detail(owner, conversation) == old_detail, "Удалена чужая история или вторая закладка")
    problem(owner.request("GET", path1), 404, "NOT_FOUND")
    require(success(submit(owner, csrf, refresh, key), 202) == response
            and latest(owner, response["id"]) == priced, "Удаление закладки повредило принятое обновление цен")
    problem(submit(owner, csrf, refresh), 404, "NOT_FOUND")
    print("test: T09 два снимка одного диалога, повтор/гонка, права, прогулка, очистка и новое обновление цены")
    return credentials, profile, path2, saved2, conversation, old_detail


def after_trips_restart(port, state):
    credentials, profile, path, saved, conversation, history = state
    browser = Browser(port)
    csrf, _ = me(browser)
    require(require_profile(browser.request("POST", "/auth/login", credentials, csrf), 200) == profile,
            "После рестарта не найден владелец закладки")
    require(success(browser.request("GET", path), 200) == saved
            and success(browser.request("GET", "/trips"), 200) == [saved]
            and detail(browser, conversation) == history, "Рестарт изменил снимок или диалог")
    print("test: T09 сохранённая поездка и переписка доступны после нового входа и рестарта")
