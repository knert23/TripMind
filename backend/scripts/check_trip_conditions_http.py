"""T37: HTTP F1 on an isolated fixture PostgreSQL only."""
import argparse
from check_conversation_http import account, create, detail, post, success
from check_identity_http import require
from check_search_http import begin, search_body, wait_for

F1 = "Из Москвы в Стамбул с 10 по 17 июня 2027 года, двое взрослых, бюджет 1 200 долларов, люблю историю"


def check_conditions(port, sql=None):
    browser, token, _, _ = account(port)
    def check_message(conversation, text, **fields):
        return success(post(browser, conversation, token, {"text": text, **fields}), 201)

    example = create(browser, token)
    happy = check_message(example, F1)
    criteria = happy["proposal"]["criteria"]
    require(happy["action"] == "PROPOSE_SEARCH" and criteria["originCityId"] == "RU:MOW"
            and criteria["destinationCityId"] == "TR:IST" and criteria["outboundDate"] == "2027-06-10"
            and criteria["returnDate"] == "2027-06-17" and criteria["adults"] == 2
            and criteria["budget"] == {"amount": 1200, "currency": "USD"} and criteria["interests"] == ["история"],
            "F1 не извлёк ожидаемые условия")
    require(detail(browser, example)["searches"] == [], "Диалог запустил поиск до подтверждения")

    # Natural multi-turn request: retain destination and solo traveler, and never search without consent.
    partial = create(browser, token)
    first = check_message(partial, "Хочу улететь в Стамбул, лечу один")
    require(first["action"] == "CLARIFY"
            and first["criteriaDraft"]["destinationCityId"] == "TR:IST"
            and first["criteriaDraft"]["adults"] == 1
            and first["missingFields"] == ["originCityId", "outboundDate", "returnDate", "budget", "stayTypes"]
            and "proposal" not in first, "Начальный текст не сохранил направление и одного путешественника")
    second = check_message(partial, "Из Москвы, с 10 по 17 июня 2027, бюджет 1200 USD")
    require(second["action"] == "CLARIFY" and second["missingFields"] == ["stayTypes"]
            and second["criteriaDraft"]["destinationCityId"] == "TR:IST"
            and second["criteriaDraft"]["adults"] == 1 and "proposal" not in second,
            "Ранее указанные условия потеряны или автоматически выбрано жильё")
    final = check_message(partial, "Отель")
    require(final["action"] == "PROPOSE_SEARCH"
            and final["proposal"]["criteria"]["destinationCityId"] == "TR:IST"
            and final["proposal"]["criteria"]["adults"] == 1
            and final["proposal"]["criteria"]["stayTypes"] == ["HOTEL"]
            and detail(browser, partial)["searches"] == [],
            "Уточнение жилья не сохранило черновик или запустило поиск до подтверждения")

    holiday = create(browser, token)
    holiday_first = check_message(holiday, "Хочу во вьетнам на новый год один")
    require(holiday_first["action"] == "CLARIFY"
            and holiday_first["criteriaDraft"]["destinationText"].lower() == "вьетнам"
            and holiday_first["criteriaDraft"]["adults"] == 1
            and "outboundDate" not in holiday_first["criteriaDraft"]
            and "returnDate" not in holiday_first["criteriaDraft"]
            and "adults" not in holiday_first["missingFields"]
            and "Новый год" in holiday_first["assistantMessage"]["text"]
            and holiday_first["cityChoices"][0]["role"] == "DESTINATION"
            and len(holiday_first["cityChoices"][0]["cities"]) >= 3
            and detail(browser, holiday)["searches"] == [],
            "Праздничная поездка потеряла известные параметры или назначила даты без согласия")

    area = create(browser, token)
    ambiguous = check_message(area, "В Турцию на неделю в июне")
    require(ambiguous["action"] == "CLARIFY" and ambiguous["criteriaDraft"]["durationNights"] == 7
            and len(ambiguous["cityChoices"][0]["cities"]) >= 2 and "outboundDate" in ambiguous["missingFields"]
            and "proposal" not in ambiguous, "Страна и месяц стали неоднозначным поиском")
    unknown = check_message(create(browser, token), "Из Москвы в Атлантиду")
    require(unknown["action"] == "CLARIFY" and "destinationCityId" in unknown["missingFields"]
            and "cityChoices" not in unknown, "Неизвестный город принят за допустимое направление")

    dispute = create(browser, token)
    contested = check_message(dispute, F1, form={"adults": 3})
    require(contested["action"] == "CLARIFY" and contested["conflictingFields"] == ["adults"]
            and "proposal" not in contested and "adults" not in contested["criteriaDraft"],
            "Конфликт текста и формы разрешился без пользователя")
    corrected = check_message(dispute, "Двое взрослых")
    require(corrected["action"] == "PROPOSE_SEARCH" and corrected["proposal"]["criteria"] == criteria,
            "Уточнение в том же разговоре не дало исходные согласованные данные")
    for conversation in (area, dispute, example):
        require(detail(browser, conversation)["searches"] == [], "Уточнение израсходовало поисковый запрос")

    approved = begin(browser, token, {**search_body(dispute, corrected["proposal"]["criteria"]),
                     "proposalMessageId": corrected["assistantMessage"]["id"]})
    result = wait_for(browser, approved["id"])
    require(result["status"] == "COMPLETED" and len(result["options"]) == 3 and result["criteria"] == criteria,
            "После подтверждения поиск не получил согласованный запрос F1")
    if sql is not None:
        require(sql(f"SELECT count(*) FROM search_jobs WHERE conversation_id = '{dispute}'") == "1",
                "После одного согласия должно быть ровно одно задание")
    print("test: T37 F1 — текст, неоднозначность, неизвестный город, конфликт и уточнение; поиск только по подтверждению")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--port", type=int, help="локальный порт существующей временной PostgreSQL/Spring test")
    mode.add_argument("--smoke", action="store_true", help="поднять и убрать временные окружения")
    args = parser.parse_args()
    if args.smoke:
        import smoke_postgres
        baseline = smoke_postgres.check_a
        from check_agent_scope_http import check_scope
        def with_dialogue(port, sql):
            baseline(port, sql)
            check_scope(port, sql)
            check_conditions(port, sql)
        smoke_postgres.check_a = with_dialogue
        smoke_postgres.main()
    else:
        check_conditions(args.port)
