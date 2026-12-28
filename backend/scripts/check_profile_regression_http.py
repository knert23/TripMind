"""Сквозные B3–B5. Профили и исходные закладки создаёт check_transfer_http.py (B1/B2)."""

from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass
from threading import Barrier
from os import environ

from check_conversation_http import create, detail, post, success
from check_identity_http import Browser, me, problem, require, require_profile
from check_search_http import begin, search_body, submit, wait_for
from check_transfer_http import TransferCase


@dataclass
class Prepared:
    case: TransferCase
    second: str
    moved_history: dict
    second_history: dict


@dataclass
class Member:
    baseline: Prepared
    browser: Browser
    csrf: str


def prepare_for_restart(scenarios):
    prepared = []
    for case in scenarios:
        browser = case.browser
        csrf, _ = me(browser, case.profile)
        second = create(browser, csrf)
        success(post(browser, second, csrf, {"text": "Вторая поездка. Ручная форма."}), 201)
        moved_history = detail(browser, case.conversation)
        second_history = detail(browser, second)
        require([row["id"] for row in success(browser.request("GET", "/conversations"), 200)]
                == [second, case.conversation], "Перед рестартом последний разговор должен быть первым")
        require(success(browser.request("GET", "/trips"), 200) == [case.saved],
                "Второй диалог не должен автоматически создавать закладку")
        require(success(browser.request("POST", "/auth/logout", token=csrf), 204) is None,
                "Не удалось завершить первую сессию")
        me(browser)
        for path in ("/conversations", "/trips", f"/trips/{case.saved['id']}"):
            problem(browser.request("GET", path), 401, "AUTH_REQUIRED")
        for path in (f"/conversations/{case.conversation}", f"/searches/{case.search}"):
            problem(browser.request("GET", path), 404, "NOT_FOUND")
        prepared.append(Prepared(case, second, moved_history, second_history))
    return prepared


def sign_back_in(port, baseline):
    browser = Browser(port)
    csrf, _ = me(browser)
    case = baseline.case
    require(require_profile(browser.request("POST", "/auth/login", case.credentials, csrf), 200) == case.profile,
            "Другая сессия после рестарта не получила тот же профиль")
    token, _ = me(browser, case.profile)
    require([row["id"] for row in success(browser.request("GET", "/conversations"), 200)] ==
            [baseline.second, case.conversation], "B3: неверный порядок истории или перенесён первый гостевой разговор")
    require(success(browser.request("GET", "/trips"), 200) == [case.saved]
            and detail(browser, case.conversation) == baseline.moved_history
            and detail(browser, baseline.second) == baseline.second_history,
            "B3: история или исходный снимок изменились после рестарта")
    problem(browser.request("GET", f"/conversations/{case.excluded_conversation}"), 404, "NOT_FOUND")
    return Member(baseline, browser, token)


def continue_each(member):
    case, browser, csrf = member.baseline.case, member.browser, member.csrf
    second = member.baseline.second
    initial = {case.conversation: detail(browser, case.conversation), second: detail(browser, second)}
    for current, other in ((case.conversation, second), (second, case.conversation)):
        previous_current = detail(browser, current)
        previous_other = detail(browser, other)
        result = success(post(browser, current, csrf, {"text": "А если на день позже?"}), 201)
        after = detail(browser, current)
        require(after["messages"] == previous_current["messages"] + [result["userMessage"], result["assistantMessage"]]
                and [message["sequence"] for message in after["messages"]] == list(range(1, len(after["messages"]) + 1))
                and detail(browser, other) == previous_other, "B3: при дополнении смешались реплики двух диалогов")
        require(success(browser.request("GET", "/conversations"), 200)[0]["id"] == current,
                "B3: последняя активность не переместила разговор вверх")
    require(all(detail(browser, id_)["messages"][:len(old["messages"])] == old["messages"]
                for id_, old in initial.items()), "B3: потеряны исходные реплики")


def sql_footprint(sql):
    # Считаем явно только устойчивые доменные данные, не инфраструктуру Flyway и не сессии.
    return sql("""
        SELECT (SELECT count(*) FROM users), (SELECT count(*) FROM conversations), (SELECT count(*) FROM messages),
               (SELECT count(*) FROM search_jobs), (SELECT count(*) FROM search_options),
               (SELECT count(*) FROM walks), (SELECT count(*) FROM saved_trips);
    """)


def hidden(reply):
    problem(reply, 404, "NOT_FOUND")
    require(set(reply[2]) == {"code", "message"}, "B4: чужой ответ раскрыл поля объекта или метаданные")


def deny_foreign(attacker, owner, sql, walk_http):
    browser, csrf = attacker.browser, attacker.csrf
    foreign = owner.baseline.case
    own = attacker.baseline.case
    source = wait_for(owner.browser, foreign.search)
    saved = success(owner.browser.request("GET", f"/trips/{foreign.saved['id']}"), 200)
    foreign_pair = {"searchId": foreign.search, "optionId": saved["sourceOptionId"]}
    conversation_before = detail(owner.browser, foreign.conversation)
    listings_before = success(owner.browser.request("GET", "/trips"), 200)
    before = sql_footprint(sql)

    for path in (f"/conversations/{foreign.conversation}", f"/searches/{foreign.search}", f"/trips/{saved['id']}"):
        hidden(browser.request("GET", path))
    hidden(post(browser, foreign.conversation, csrf, {"text": "Чужая попытка записи"}))
    hidden(submit(browser, csrf, search_body(foreign.conversation)))
    hidden(submit(browser, csrf, {**search_body(own.conversation),
        "replan": {"baseOption": foreign_pair, "keepStay": True, "replace": "INBOUND_FLIGHT",
                   "inboundDepartureWindow": "MORNING"}}))
    hidden(browser.request("POST", "/trips", foreign_pair, csrf))
    for mismatched in (
            {"searchId": own.search, "optionId": foreign_pair["optionId"]},
            {"searchId": foreign.search, "optionId": own.saved["sourceOptionId"]}):
        hidden(browser.request("POST", "/trips", mismatched, csrf))
    hidden(browser.request("DELETE", f"/trips/{saved['id']}", token=csrf))
    hidden(submit(browser, csrf, {"mode": "REFRESH_PRICES", "savedTripId": saved["id"]}))
    walk_path = f"/searches/{foreign.search}/options/{saved['sourceOptionId']}/walks"
    if walk_http:
        hidden(browser.request("POST", walk_path, token=csrf))
        mismatched_walk = f"/searches/{own.search}/options/{saved['sourceOptionId']}/walks"
        hidden(browser.request("POST", mismatched_walk, token=csrf))
        problem(owner.browser.request("POST", walk_path), 403, "INVALID_CSRF")

    require(sql_footprint(sql) == before
            and detail(owner.browser, foreign.conversation) == conversation_before
            and wait_for(owner.browser, foreign.search) == source
            and success(owner.browser.request("GET", "/trips"), 200) == listings_before,
            "B4: отклонённая операция изменила чужие объекты или количество записей")

    if walk_http:
        # Положительный контрпример доказывает вызов реального обработчика для того же URL.
        barrier = Barrier(2, timeout=5)

        def create_walk():
            reader = Browser(owner.browser.port, owner.browser.cookie)
            barrier.wait()
            return reader.request("POST", walk_path, token=owner.csrf)

        with ThreadPoolExecutor(2) as pool:
            one, two = (pool.submit(create_walk) for _ in range(2))
            replies = sorted((one.result(), two.result()), key=lambda item: item[0])
        require([reply[0] for reply in replies] == [200, 201],
                f"B4: конкурентные запросы владельца ожидали 200/201, получили {[reply[0] for reply in replies]}")
        route = success(replies[0], 200)
        require(route == success(replies[1], 201)
                and route == success(owner.browser.request("POST", walk_path, token=owner.csrf), 200),
                "E1: повтор выдал другую прогулку")
        require(route.get("id") and route.get("optionId") == saved["sourceOptionId"]
                and [stop["index"] for stop in route["stops"]] == list(range(1, 8))
                and route["stops"][0]["position"] == [28.9748422, 41.0054052]
                and route["geometry"]["type"] == "MultiLineString"
                and len(route["geometry"]["coordinates"]) == 6
                and route["geometry"]["coordinates"][0][0] == [28.974972, 41.005354]
                and route["distanceMeters"] == 2410 and route["walkingSeconds"] == 2372.87,
                "E1: неверный порядок lon/lat, сегменты, остановки, дистанция или время")
        require(sql(f"SELECT count(*) FROM walks WHERE option_id = '{saved['sourceOptionId']}' "
                    "AND jsonb_array_length(legs) = 6;") == "1", "E1: переходы не сохранены или есть дубль")
        created_footprint = sql_footprint(sql)
        hidden(browser.request("POST", walk_path, token=csrf))
        require(sql_footprint(sql) == created_footprint, "B4: чужой повтор изменил уже сохранённую прогулку")


def remove_without_losing_history(member, unaffected, sql):
    case, browser, token = member.baseline.case, member.browser, member.csrf
    search = case.search
    historical = detail(browser, case.conversation)
    require(any(item["id"] == search for item in historical["searches"]),
            "B5: нет снимка выбранной выдачи перед очисткой")
    sql(f"DELETE FROM search_jobs WHERE id = '{search}';")
    problem(browser.request("GET", f"/searches/{search}"), 404, "NOT_FOUND")
    require(detail(browser, case.conversation) == historical
            and success(browser.request("GET", f"/trips/{case.saved['id']}"), 200) == case.saved,
            "B5: очистка временной выдачи изменила переписку, цены или закладку")
    unrelated = success(unaffected.browser.request("GET", "/trips"), 200)
    success(browser.request("DELETE", f"/trips/{case.saved['id']}", token=token), 204)
    require(success(browser.request("GET", "/trips"), 200) == []
            and len(success(browser.request("GET", "/conversations"), 200)) == 2
            and detail(browser, case.conversation) == historical
            and success(unaffected.browser.request("GET", "/trips"), 200) == unrelated,
            "B5: удаление закладки повредило историю или другой аккаунт")
    success(post(browser, case.conversation, token, {"text": "А если на день позже?"}), 201)
    require(len(detail(browser, case.conversation)["messages"]) == len(historical["messages"]) + 2,
            "B5: диалог больше нельзя продолжить без закладки")


def check_profile_regression(port, prepared, sql):
    registered, logged_in = (sign_back_in(port, data) for data in prepared)
    continue_each(registered)
    continue_each(logged_in)
    print("test: T11 B3 — две учётные записи, выход, рестарт, новый браузер, два диалога и A2, независимые реплики")
    walk_http = environ.get("TRIPMIND_SMOKE_CHECK_WALK_HTTP") == "1"
    deny_foreign(registered, logged_in, sql, walk_http)
    deny_foreign(logged_in, registered, sql, walk_http)
    print("test: T11 B4 — двусторонние HTTP 404, проверка связи поиск/вариант, чужие записи не изменились")
    if walk_http:
        print("test: T11 B4 walk HTTP — тот же URL: чужой 404, хозяин получил прогулку")
    else:
        print("test: T11 B4 walk HTTP не запрошен; включите TRIPMIND_SMOKE_CHECK_WALK_HTTP=1")
    remove_without_losing_history(registered, logged_in, sql)
    print("test: T11 B5 — очистка выдачи и удаление закладки не изменили два диалога, снимок или другой аккаунт")


def check_degraded_walk(port):
    browser = Browser(port)
    csrf, _ = me(browser)
    conversation = create(browser, csrf)
    search = wait_for(browser, begin(browser, csrf, search_body(conversation))["id"])
    option = search["options"][0]["id"]
    walk_path = f"/searches/{search['id']}/options/{option}/walks"
    walk = success(browser.request("POST", walk_path, token=csrf), 201)
    require(len(walk["stops"]) == 7 and "geometry" not in walk and "distanceMeters" not in walk
            and "walkingSeconds" not in walk and any(w["code"] == "ROUTING_UNAVAILABLE" for w in walk["warnings"]),
            "T31: при сбое Routing должны сохраниться только остановки, без выдуманных метрик")
    require(success(browser.request("POST", walk_path, token=csrf), 200) == walk,
            "T31: повтор результата с ошибкой Routing не воспроизводится")
    print("test: T31 сбой Routing — 7 остановок сохранены без геометрии, времени и дистанции")
