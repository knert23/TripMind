"""T39/F3: подтверждение точечной замены, неизменность A1 и архив. Только временный профиль test."""
import argparse
from uuid import uuid4

from check_conversation_http import account, create, detail, post, success
from check_identity_http import Browser, me, problem, require, require_profile
from check_search_http import A, begin, search_body, submit, wait_for

ASK = "Оставь этот отель и замени обратный рейс на утренний"


def reply(browser, token, conversation, text, **fields):
    return success(post(browser, conversation, token, {"text": text, **fields}), 201)


def start_original(browser, token, conversation, criteria=A):
    proposed = reply(browser, token, conversation, "Из Москвы в Стамбул", form=criteria)
    return wait_for(browser, begin(browser, token, {**search_body(conversation, criteria),
                    "proposalMessageId": proposed["assistantMessage"]["id"]})["id"])


def confirmation(message, conversation):
    proposal = message["proposal"]
    return {**search_body(conversation, proposal["criteria"]), "proposalMessageId": message["assistantMessage"]["id"],
            "replan": proposal["replan"]}


def check_replan(port, sql=None):
    browser, token, credentials, profile = account(port)
    stranger, stranger_token, _, _ = account(port)
    conversation = create(browser, token)
    foreign = create(stranger, stranger_token)
    initial = start_original(browser, token, conversation)
    original = initial["options"][0]
    pin = {"searchId": initial["id"], "optionId": original["id"]}
    require(original["price"]["total"]["amount"] == 950, "Нет исходного A1")
    saved = success(browser.request("POST", "/trips", pin, token), 201)
    stored = "/trips/" + saved["id"]

    no_card = reply(browser, token, conversation, ASK)
    require(no_card["action"] == "CLARIFY" and "Выберите карточку" in no_card["assistantMessage"]["text"]
            and "proposal" not in no_card, "Модель сама выбрала жильё или карточку")
    before = detail(browser, conversation)
    asked_date = reply(browser, token, conversation, "А если на день позже?")
    require(asked_date["action"] == "CLARIFY" and asked_date["missingFields"] == ["dateToShift"]
            and detail(browser, conversation)["criteria"] == before["criteria"], "Даты изменились без уточнения")
    proposed = reply(browser, token, conversation, ASK, selectedOption=pin)
    require(proposed["action"] == "PROPOSE_SEARCH"
            and proposed["proposal"]["criteria"] == A
            and proposed["proposal"]["replan"] == {"baseOption": pin, "keepStay": True, "replace": "INBOUND_FLIGHT",
                                                   "inboundDepartureWindow": "MORNING"},
            "Повторный подбор не закрепил исходное жильё или условия")
    require(len(detail(browser, conversation)["searches"]) == 1, "Реплика без подтверждения создала поиск")

    accepted_request = confirmation(proposed, conversation)
    tampered = {**accepted_request, "replan": {**accepted_request["replan"], "inboundDepartureWindow": "EVENING"}}
    problem(submit(browser, token, tampered), 400, "VALIDATION_ERROR")
    missing = {k: v for k, v in accepted_request.items() if k != "replan"}
    problem(submit(browser, token, missing), 400, "VALIDATION_ERROR")
    manual = {k: v for k, v in accepted_request.items() if k != "proposalMessageId"}
    problem(submit(browser, token, {**manual, "criteria": {**A, "adults": 3}}), 400, "VALIDATION_ERROR")
    problem(submit(stranger, stranger_token, {**manual, "conversationId": foreign}), 404, "NOT_FOUND")
    require(len(detail(browser, conversation)["searches"]) == 1, "Проверки согласия создали лишний поиск")

    key = str(uuid4())
    accepted = begin(browser, token, accepted_request, key)
    require(begin(browser, token, accepted_request, key) == accepted, "Повтор подтверждения изменил searchId")
    next_search = wait_for(browser, accepted["id"])
    require(next_search["id"] != initial["id"] and next_search["conversationId"] == conversation
            and next_search["status"] == "COMPLETED" and next_search["criteria"] == A
            and len(next_search["options"]) == 1, "Не получена независимая выдача в том же разговоре")
    new = next_search["options"][0]
    require(new["price"]["total"]["amount"] == 986 and new["price"]["roundTrip"]["amount"] == 807
            and new["price"]["stay"] == original["price"]["stay"] and new["stay"] == original["stay"]
            and new["outbound"] == original["outbound"] and new["inbound"][0]["number"] == "PC 388"
            and new["inbound"][0]["departure"] == "2027-06-17T09:45:00"
            and new["id"] != original["id"], "Изменены закреплённые компоненты или неверно пересчитано 986")
    require(success(browser.request("GET", stored), 200) == saved, "Сохранённый A1 был перезаписан")
    require(len(detail(browser, conversation)["searches"]) == 2, "История не содержит ровно две версии")

    if sql is not None:
        count = sql(f"SELECT count(*) FROM search_jobs WHERE conversation_id = '{conversation}'")
        require(count == "2", "В одной беседе должно быть ровно два поиска")
        sql(f"DELETE FROM search_jobs WHERE id IN ('{initial['id']}','{next_search['id']}');")
    success(browser.request("POST", "/auth/logout", token=token), 204)
    reopened = Browser(port)
    login_csrf, _ = me(reopened)
    require(require_profile(reopened.request("POST", "/auth/login", credentials, login_csrf), 200) == profile,
            "Повторный вход после пересчёта не удался")
    history = detail(reopened, conversation)
    require(history["latestSearchId"] == next_search["id"]
            and [row["id"] for row in history["searches"]] == [initial["id"], next_search["id"]]
            and history["searches"][0]["options"][0]["price"]["total"]["amount"] == 950
            and history["searches"][1]["options"][0]["price"]["total"]["amount"] == 986
            and success(reopened.request("GET", stored), 200) == saved,
            "Утрачена прежняя выдача, новый снимок или независимая закладка")
    if sql is not None:
        require(sql(f"SELECT count(*) FROM search_jobs WHERE conversation_id = '{conversation}'") == "0",
                "Чтение истории и закладки запустило новый поиск")

    # Частичная версия сохраняется даже без выбора карточки пользователем.
    partial_dialogue = create(reopened, me(reopened, profile)[0])
    partial_criteria = {**A, "budget": {"amount": 1200, "currency": "EUR"}}
    partial = start_original(reopened, me(reopened, profile)[0], partial_dialogue, partial_criteria)
    require(partial["status"] == "PARTIAL" and partial["warnings"], "Нет частичной тестовой выдачи")
    if sql is not None:
        sql(f"DELETE FROM search_jobs WHERE id = '{partial['id']}'")
    archive = detail(reopened, partial_dialogue)
    require(archive["searches"] == [partial], "Частичная версия исчезла или исказилась в истории")
    print("test: T39 F3 — подтверждение, 986 USD, два поиска, A1/жильё/условия, архив завершённой и частичной версии")


def check_no_morning(port):
    browser, token, _, _ = account(port)
    conversation = create(browser, token)
    initial = start_original(browser, token, conversation)
    old = initial["options"][0]
    pin = {"searchId": initial["id"], "optionId": old["id"]}
    require(old["price"]["total"]["amount"] == 950, "Невозможность замены испортила стартовый A1")
    proposed = reply(browser, token, conversation, ASK, selectedOption=pin)
    accepted = begin(browser, token, confirmation(proposed, conversation))
    result = wait_for(browser, accepted["id"])
    require(result["status"] == "COMPLETED" and not result["options"]
            and any(w["code"] == "REPLAN_NO_MATCH" and "Другого обратного рейса" in w["message"] for w in result["warnings"])
            and detail(browser, conversation)["searches"][0]["options"][0] == old,
            "Без утренней замены нет понятной причины или потерян исходный вариант")
    print("test: T39 без утреннего рейса — пустой результат с причиной, исходный A1 сохранён")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--port", type=int)
    mode.add_argument("--smoke", action="store_true")
    args = parser.parse_args()
    if args.smoke:
        import smoke_postgres
        from check_agent_scope_http import check_scope
        from check_trip_conditions_http import check_conditions
        from check_snapshot_explanation_http import check_explanation
        baseline, launch = smoke_postgres.check_a, smoke_postgres.check_app
        def with_dialogue(port, sql):
            baseline(port, sql)
            check_scope(port, sql)
            check_conditions(port, sql)
            check_explanation(port, sql)
            check_replan(port, sql)
        def with_no_morning(profile, env, logfile, offline, **kwargs):
            result = launch(profile, env, logfile, offline, **kwargs)
            if profile == "test" and logfile.name == "search-failed.log":
                launch(profile, {**env, "TRIPMIND_TEST_SEARCH_FIXTURE": "NO_MORNING_REPLACEMENT"},
                       logfile.with_name("search-no-morning.log"), offline, probe=check_no_morning)
            return result
        smoke_postgres.check_a = with_dialogue
        smoke_postgres.check_app = with_no_morning
        smoke_postgres.main()
    else:
        check_replan(args.port)
