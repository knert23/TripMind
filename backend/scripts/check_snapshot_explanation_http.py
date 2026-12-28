"""T38: ответы в F3 из серверных снимков, только временный PostgreSQL и локальный HTTP."""
import argparse
from uuid import uuid4
from check_conversation_http import account, create, detail, post, success
from check_identity_http import require, problem
from check_search_http import A, begin, search_body, wait_for


def check_explanation(port, sql=None):
    browser, token, _, _ = account(port)
    stranger, stranger_token, _, _ = account(port)
    conversation = create(browser, token)
    other = create(stranger, stranger_token)

    def ask(text, **fields):
        return success(post(browser, conversation, token, {"text": text, **fields}), 201)

    offer = ask("Из Москвы в Стамбул", form=A)
    accepted = begin(browser, token, {**search_body(conversation), "proposalMessageId": offer["assistantMessage"]["id"]})
    captured = wait_for(browser, accepted["id"])
    require(len(captured["options"]) == 3, "Проверочная выдача A недоступна")
    immutable = detail(browser, conversation)["searches"]
    price = ask("Почему второй вариант дороже?")
    answer = price["assistantMessage"]["text"]
    require(price["action"] == "COMPARE" and "138 USD" in answer and "+36 USD" in answer and "+102 USD" in answer,
            "Ответ о варианте 2 не объясняет разницу A1/A2")
    timing = ask("Когда обратный рейс у первого и второго вариантов?")
    answer = timing["assistantMessage"]["text"]
    require(timing["action"] == "COMPARE" and "местные даты" in answer.lower()
            and "18.06.2027 02:55" in answer and "на следующий день" in answer
            and "17.06.2027" in answer, "Дата ночного возвращения потеряна или сдвинута")
    for text in ("Почему этот вариант дороже?", "Почему четвёртый вариант дороже?", "Почему вариант 99 дороже?"):
        reply = ask(text)
        require(reply["action"] == "CLARIFY" and "укажите её номер" in reply["assistantMessage"]["text"],
                "Неоднозначная или отсутствующая карточка разрешилась молча")
    second = {"searchId": accepted["id"], "optionId": captured["options"][1]["id"]}
    problem(post(stranger, other, stranger_token, {"text": "Почему этот вариант дороже?",
            "selectedOption": second}), 404, "NOT_FOUND")
    unknown = {"searchId": accepted["id"], "optionId": str(uuid4())}
    problem(post(browser, conversation, token, {"text": "Почему этот вариант дороже?",
            "selectedOption": unknown}), 404, "NOT_FOUND")
    ask("Смотрю этот вариант", selectedOption=second)
    reply = ask("Почему этот вариант дороже?")
    require("Вариант 2 дороже варианта 1 на 138 USD" in reply["assistantMessage"]["text"],
            "Не использована явно выбранная A2")
    rating = ask("Сравни рейтинг первого и второго вариантов")
    require(rating["action"] == "COMPARE" and "разной шкалой" in rating["assistantMessage"]["text"],
            "Оценки выданы без ограничения сравнимости")
    require(detail(browser, conversation)["searches"] == immutable, "Сравнение изменило или обновило выдачу")
    if sql is not None:
        require(sql(f"SELECT count(*) FROM search_jobs WHERE conversation_id = '{conversation}'") == "1",
                "Сравнение создало запрос новых цен")
    print("test: T38 F3 — 138/36/102 USD, ночная дата, выбор/номера, оценки, scope 404; новых поисков нет")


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
        baseline = smoke_postgres.check_a
        def with_dialogue(port, sql):
            baseline(port, sql)
            check_scope(port, sql)
            check_conditions(port, sql)
            check_explanation(port, sql)
        smoke_postgres.check_a = with_dialogue
        smoke_postgres.main()
    else:
        check_explanation(args.port)
