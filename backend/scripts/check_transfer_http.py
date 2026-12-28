"""Проверки B1/B2 и конкурентного переноса T10 на временной PostgreSQL."""

from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass
import secrets
from threading import Barrier
from uuid import uuid4

from check_conversation_http import account, create, detail, post, success
from check_identity_http import Browser, me, problem, require
from check_search_http import A, begin, search_body, submit, wait_for


@dataclass
class TransferCase:
    browser: Browser
    credentials: dict
    profile: dict
    excluded_conversation: str
    conversation: str
    search: str
    saved: dict


def credentials():
    return {"email": f"t10-{secrets.token_hex(6)}@example.test", "password": "local-test-identity"}


def ownership(sql, conversation):
    row = sql(f"SELECT coalesce(user_id::text,''), coalesce(guest_session_id::text,'') "
              f"FROM conversations WHERE id = '{conversation}';")
    return tuple(row.split("|"))


def check_one(port, sql, mode):
    guest = Browser(port)
    csrf, _ = me(guest)
    old_cookie = guest.cookie
    first, second = create(guest, csrf), create(guest, csrf)
    binding = ownership(sql, first)[1]
    require(binding and binding != old_cookie and ownership(sql, second) == ("", binding),
            "Два гостевых диалога имеют разные маркеры или используют JSESSIONID напрямую")

    msg = {"text": "Из Москвы в Стамбул", "form": A}
    unwanted = success(post(guest, first, csrf, msg), 201)
    first_search = wait_for(guest, begin(guest, csrf, search_body(first))["id"])
    msg_key = str(uuid4())
    recorded = success(post(guest, second, csrf, msg, msg_key), 201)
    search_key = str(uuid4())
    selected_request = search_body(second)
    accepted = begin(guest, csrf, selected_request, search_key)
    remembered = wait_for(guest, accepted["id"])
    require(remembered["status"] == "COMPLETED" and len(remembered["options"]) == 3, "Нет исходного набора A")
    pending_bookmark = {"searchId": accepted["id"], "optionId": remembered["options"][1]["id"]}
    success(post(guest, second, csrf, {"text": "Выбираю второй вариант", "selectedOption": pending_bookmark}), 201)
    before = detail(guest, second)
    require(before["selectedOption"] == pending_bookmark, "Гостевой выбор варианта A2 не сохранился в диалоге")
    saved_count = sql("SELECT count(*) FROM saved_trips;")

    foreign = Browser(port)
    foreign_csrf, _ = me(foreign)
    foreign_dialogue = create(foreign, foreign_csrf)
    if mode == "login":
        _, _, login, existing_profile = account(port)
        incorrect = {**login, "password": "wrong-local-password", "guestConversationId": second}
        problem(guest.request("POST", "/auth/login", incorrect, csrf), 401, "INVALID_CREDENTIALS")
        duplicate = {**login, "guestConversationId": second}
        problem(guest.request("POST", "/auth/register", duplicate, csrf), 409, "DUPLICATE_EMAIL")
    else:
        login, existing_profile = credentials(), None

    foreign_login = credentials()
    problem(foreign.request("POST", "/auth/register", {**foreign_login, "guestConversationId": second}, foreign_csrf),
            404, "NOT_FOUND")
    require(sql(f"SELECT count(*) FROM users WHERE email = '{foreign_login['email']}';") == "0",
            "Попытка переноса чужого диалога создала аккаунт")
    problem(guest.request("POST", f"/auth/{mode}", {**login, "guestConversationId": foreign_dialogue}, csrf),
            404, "NOT_FOUND")
    require(guest.cookie == old_cookie and ownership(sql, first) == ("", binding)
            and ownership(sql, second) == ("", binding) and detail(guest, second) == before
            and detail(guest, first)["messages"][1] == unwanted["assistantMessage"],
            "Ошибки или отказ от входа изменили сессию, переписку или подбор")
    if mode == "register":
        require(sql(f"SELECT count(*) FROM users WHERE email = '{login['email']}';") == "0",
                "Ошибочная регистрация оставила запись")
    problem(guest.request("POST", "/trips", pending_bookmark, csrf), 401, "AUTH_REQUIRED")
    require(sql("SELECT count(*) FROM saved_trips;") == saved_count,
            "Отмена или неудачная авторизация создала личную закладку")

    reply = success(guest.request("POST", f"/auth/{mode}", {**login, "guestConversationId": second}, csrf),
                    201 if mode == "register" else 200)
    require(set(reply) == {"profile", "transferredConversationId"} and reply["transferredConversationId"] == second,
            "Успешная авторизация не идентифицировала ровно целевой диалог")
    profile = reply["profile"]
    require(set(profile) == {"id", "email"} and (existing_profile is None or profile == existing_profile)
            and profile["email"] == login["email"] and guest.cookie != old_cookie,
            "Смена сессии или профиль после переноса неверны")
    problem(guest.request("POST", "/trips", pending_bookmark, csrf), 403, "INVALID_CSRF")
    member_csrf, _ = me(guest, profile)
    require(ownership(sql, second) == (profile["id"], "") and ownership(sql, first) == ("", binding),
            "Перенесён другой разговор или осталась гостевая привязка у цели")
    require([row["id"] for row in success(guest.request("GET", "/conversations"), 200)] == [second],
            "В историю аккаунта попал другой гостевой разговор")
    require(detail(guest, second) == before and wait_for(guest, accepted["id"]) == remembered,
            "Снимки, сообщения, поиск или варианты изменились при переносе")
    problem(guest.request("GET", f"/conversations/{first}"), 404, "NOT_FOUND")
    problem(guest.request("GET", f"/searches/{first_search['id']}"), 404, "NOT_FOUND")
    problem(Browser(port, old_cookie).request("GET", f"/conversations/{second}"), 404, "NOT_FOUND")
    require(success(guest.request("GET", "/trips"), 200) == [], "Вход сам создал закладку")

    require(success(post(guest, second, member_csrf, msg, msg_key), 201) == recorded,
            "Ключ реплики не пережил смену владельца")
    require(success(submit(guest, member_csrf, selected_request, search_key), 202) == accepted,
            "Ключ поиска не пережил смену владельца")
    problem(post(guest, second, member_csrf, {"text": "Другая реплика"}, msg_key), 409, "IDEMPOTENCY_CONFLICT")
    problem(submit(guest, member_csrf, search_body(second, {**A, "adults": 3}), search_key),
            409, "IDEMPOTENCY_CONFLICT")
    require(detail(guest, second) == before, "Повторы добавили новые строки")

    wrong_bookmark = {"searchId": first_search["id"], "optionId": first_search["options"][0]["id"]}
    problem(guest.request("POST", "/trips", wrong_bookmark, member_csrf), 404, "NOT_FOUND")
    saved = success(guest.request("POST", "/trips", pending_bookmark, member_csrf), 201)
    require(saved["conversationId"] == second and saved["sourceSearchId"] == accepted["id"]
            and saved["option"] == remembered["options"][1],
            "Клиент не смог сохранить первоначальную пару после смены сессии")
    require(success(guest.request("POST", "/trips", pending_bookmark, member_csrf), 200) == saved
            and success(guest.request("GET", "/trips"), 200) == [saved], "Повтор создал лишнюю закладку")
    return TransferCase(guest, login, profile, first, second, accepted["id"], saved)


def check_race(port, sql):
    guest = Browser(port)
    csrf, _ = me(guest)
    dialogs = [create(guest, csrf), create(guest, csrf)]
    candidates = [credentials(), credentials()]
    ready = Barrier(2, timeout=5)

    def transfer(index):
        client = Browser(port, guest.cookie)
        ready.wait()
        reply = client.request("POST", "/auth/register",
                               {**candidates[index], "guestConversationId": dialogs[index]}, csrf)
        return client, reply

    with ThreadPoolExecutor(2) as executor:
        responses = [executor.submit(transfer, i) for i in range(2)]
        results = [response.result() for response in responses]
    successful = [index for index, (_, response) in enumerate(results) if response[0] == 201]
    require(len(successful) == 1, "Параллельные регистрации перенесли оба разговора одной сессии")
    winner = successful[0]
    loser = 1 - winner
    browser, reply = results[winner]
    outcome = success(reply, 201)
    require(outcome["transferredConversationId"] == dialogs[winner], "Перенесён не тот разговор в гонке")
    denied = results[loser][1]
    error = {403: "INVALID_CSRF", 404: "NOT_FOUND"}.get(denied[0], "UNEXPECTED")
    problem(denied, 403 if error == "INVALID_CSRF" else 404, error)
    require(sql(f"SELECT count(*) FROM users WHERE email = '{candidates[loser]['email']}';") == "0"
            and ownership(sql, dialogs[loser])[0] == "" and ownership(sql, dialogs[loser])[1],
            "Проигравший запрос создал запись или изменил чужую гостевую привязку")
    me(browser, outcome["profile"])
    require([item["id"] for item in success(browser.request("GET", "/conversations"), 200)] == [dialogs[winner]],
            "Победитель гонки видит более одного разговора")


def check_transfer(port, sql):
    registered = check_one(port, sql, "register")
    logged_in = check_one(port, sql, "login")
    check_race(port, sql)
    print("test: T10 B1/B2, два гостевых диалога, обе авторизации, гонка, повторы реплик/поисков и отложенная закладка")
    return registered, logged_in
