"""Проверка HTTP-контракта T05 на временном приложении и тестовой PostgreSQL."""

from concurrent.futures import ThreadPoolExecutor
from http.client import HTTPConnection
from http.cookies import SimpleCookie
import json
import secrets
from threading import Barrier


def require(condition, detail):
    if not condition:
        raise RuntimeError(detail)


class Browser:
    def __init__(self, port, cookie=None):
        self.port = port
        self.cookie = cookie

    def request(self, method, path, body=None, token=None, *, raw=None, idempotency_key=None):
        headers = {}
        if self.cookie:
            headers["Cookie"] = f"JSESSIONID={self.cookie}"
        if token:
            headers["X-CSRF-Token"] = token
        if idempotency_key:
            headers["Idempotency-Key"] = idempotency_key
        content = raw if raw is not None else json.dumps(body).encode() if body is not None else None
        if content is not None:
            headers["Content-Type"] = "application/json"
        connection = HTTPConnection("127.0.0.1", self.port, timeout=8)
        try:
            connection.request(method, f"/api/v1{path}", body=content, headers=headers)
            response = connection.getresponse()
            fields = {name.lower(): value for name, value in response.getheaders()}
            data = response.read()
            cookies = SimpleCookie()
            for name, value in response.getheaders():
                if name.lower() == "set-cookie":
                    cookies.load(value)
            if "JSESSIONID" in cookies:
                self.cookie = cookies["JSESSIONID"].value or None
            return response.status, fields, json.loads(data) if data else None
        finally:
            connection.close()


def problem(reply, expected_status, expected_code):
    status, fields, body = reply
    # Отчёт не публикует тело ответа или cookie: они могут содержать чувствительные данные.
    require(status == expected_status, f"identity: HTTP {status}, ожидался {expected_status} ({expected_code})")
    require(body and body.get("code") == expected_code and isinstance(body.get("message"), str),
            f"identity: ожидался JSON Problem {expected_code}")
    require("no-store" in fields.get("cache-control", ""), f"identity: нет no-store для {expected_code}")


def me(client, profile=None):
    status, headers, body = reply = client.request("GET", "/me")
    token = headers.get("x-csrf-token")
    require(token and client.cookie, "GET /me не выдал токен и сессию")
    if profile is None:
        problem(reply, 401, "AUTH_REQUIRED")
    else:
        require(status == 200 and body == profile, "GET /me не вернул точный профиль")
        require("no-store" in headers.get("cache-control", ""), "GET /me: нет no-store")
    return token, headers


def require_profile(reply, status):
    actual_status, headers, body = reply
    require(actual_status == status, f"auth: HTTP {actual_status}, ожидался {status}")
    require("no-store" in headers.get("cache-control", ""), "auth: нет no-store")
    require(isinstance(body, dict) and set(body) == {"profile"}
            and isinstance(body["profile"], dict) and set(body["profile"]) == {"id", "email"},
            "Ответ входа содержит не только поля профиля")
    return body["profile"]


def check_identity(port):
    guest = Browser(port)
    token, headers = me(guest)
    cookie_header = headers["set-cookie"].lower()
    require(all(attribute in cookie_header for attribute in ("httponly", "samesite=lax", "path=/")),
            "У JSESSIONID нет обязательных cookie-атрибутов")
    guest_id = guest.cookie
    # Верхняя граница контракта: 128 символов, в кодировке UTF-8 больше 72 байт.
    password = "я" * 125 + "A8!"
    email = f"t05-{secrets.token_hex(6)}@example.test"
    register = {"email": email.upper(), "password": password}
    requested_transfer = {**register, "guestConversationId": "7fb86d9a-d5f9-47ad-96c9-7aafe9b66afe"}

    problem(guest.request("POST", "/auth/register", register), 403, "INVALID_CSRF")
    problem(guest.request("POST", f"/auth/register?_csrf={token}", register), 403, "INVALID_CSRF")
    other = Browser(port)
    other_token, _ = me(other)
    problem(other.request("POST", "/auth/register", register, token), 403, "INVALID_CSRF")
    problem(guest.request("POST", "/auth/logout", token=token), 401, "AUTH_REQUIRED")
    problem(guest.request("GET", "/trips"), 401, "AUTH_REQUIRED")
    problem(guest.request("GET", "/conversations"), 401, "AUTH_REQUIRED")
    problem(guest.request("GET", "/trips/7fb86d9a-d5f9-47ad-96c9-7aafe9b66afe"), 401, "AUTH_REQUIRED")
    problem(guest.request("DELETE", "/trips/7fb86d9a-d5f9-47ad-96c9-7aafe9b66afe", token=token),
            401, "AUTH_REQUIRED")

    problem(guest.request("POST", "/auth/register", token=token, raw=b'{"email":'), 400, "VALIDATION_ERROR")
    for body in ([], {**register, "password": "short"}, {**register, "password": 123456789},
                 {**register, "password": password + "x"}, {**register, "email": "not-email"},
                 {**register, "user_id": "7fb86d9a-d5f9-47ad-96c9-7aafe9b66afe"}, {**register, "guestConversationId": "1-1-1-1-1"}):
        problem(guest.request("POST", "/auth/register", body, token), 400, "VALIDATION_ERROR")
    problem(guest.request("POST", "/auth/register", requested_transfer, token), 404, "NOT_FOUND")
    require(guest.cookie == guest_id, "Неуспешная операция поменяла гостевую сессию")

    profile = require_profile(guest.request("POST", "/auth/register", register, token), 201)
    require(profile["email"] == email and guest.cookie != guest_id, "Не нормализован email или не сменился JSESSIONID")
    problem(guest.request("POST", "/auth/logout", token=token), 403, "INVALID_CSRF")
    old_guest = Browser(port, guest_id)
    me(old_guest)
    signed_in_token, _ = me(guest, profile)

    other_id = other.cookie
    problem(other.request("POST", "/auth/register", {**register, "email": email}, other_token), 409, "DUPLICATE_EMAIL")
    wrong_password = password[:-1] + "?"
    problem(other.request("POST", "/auth/login", {**register, "password": wrong_password}, other_token),
            401, "INVALID_CREDENTIALS")
    problem(other.request("POST", "/auth/login", {**register, "email": "missing@example.test"}, other_token),
            401, "INVALID_CREDENTIALS")
    problem(other.request("POST", "/auth/login", requested_transfer, other_token), 404, "NOT_FOUND")
    require(other.cookie == other_id, "Неверный вход или дубль поменяли гостевую сессию")

    active_id = guest.cookie
    status, result_headers, body = guest.request("POST", "/auth/logout", token=signed_in_token)
    require(status == 204 and body is None and guest.cookie is None, "Выход не очистил сессию")
    require("max-age=0" in result_headers.get("set-cookie", "").lower(), "Выход не удалил cookie")
    me(Browser(port, active_id))

    logged_in = require_profile(other.request("POST", "/auth/login", register, other_token), 200)
    require(logged_in == profile and other.cookie != other_id, "Вход не восстановил профиль или не сменил сессию")
    problem(other.request("POST", "/auth/logout", token=other_token), 403, "INVALID_CSRF")
    me(other, profile)

    # Два запроса с независимыми сессиями конкурируют за один email.
    concurrent_email = f"t05-race-{secrets.token_hex(6)}@example.test"
    ready = Barrier(2, timeout=5)

    def race():
        browser = Browser(port)
        csrf, _ = me(browser)
        ready.wait()
        reply = browser.request("POST", "/auth/register", {**register, "email": concurrent_email}, csrf)
        if reply[0] == 201:
            require_profile(reply, 201)
        else:
            problem(reply, 409, "DUPLICATE_EMAIL")
        return reply[0]

    with ThreadPoolExecutor(2) as executor:
        results = [executor.submit(race) for _ in range(2)]
        require(sorted(result.result() for result in results) == [201, 409],
                "Гонка двух регистраций создала дубль или отклонила оба запроса")

    print("test: регистрация, вход, профиль, выход; ротация сессии и CSRF; 400/401/403/404/409; гонка email")
