"""T43: оба JAR, изолированный native PostgreSQL, тот же снимок после перезапуска."""

import argparse
from contextlib import contextmanager
from html.parser import HTMLParser
from http.client import HTTPConnection
import json
import os
from pathlib import Path
import secrets
import shlex
import subprocess
import tempfile
import time
from uuid import uuid4
from zipfile import ZipFile

from check_conversation_http import account, create, detail, post, success
from check_identity_http import Browser, me, problem, require, require_profile
from check_search_http import A, begin, search_body, wait_for
from smoke_postgres import ROOT, free_port, pg, run


class PackagedAssets(HTMLParser):
    def __init__(self, html):
        super().__init__()
        self.scripts = []
        self.styles = []
        self.feed(html)

    def handle_starttag(self, tag, attrs):
        values = dict(attrs)
        if tag == "script" and values.get("type") == "module" and values.get("src"):
            self.scripts.append(values["src"])
        if tag == "link" and values.get("rel") == "stylesheet" and values.get("href"):
            self.styles.append(values["href"])


def raw(port, path):
    http = HTTPConnection("127.0.0.1", port, timeout=1)
    try:
        http.request("GET", path)
        response = http.getresponse()
        return response.status, response.getheader("Content-Type", ""), response.read()
    finally:
        http.close()


def inspect(default_jar, spa_jar, sentinel):
    with ZipFile(default_jar) as prototype, ZipFile(spa_jar) as web:
        base = "BOOT-INF/classes/"
        old = prototype.read(base + "static/index.html")
        index = web.read(base + "static/index.html")
        marker = base + "tripmind-spa.marker"
        require(marker not in prototype.namelist() and marker in web.namelist(), "Marker SPA не разделяет JAR")
        require(base + "static/offline.js" in prototype.namelist() and base + "static/offline.js" not in web.namelist(),
                "Прототип попал в сборку React или отсутствует в обычной сборке")
        assets = PackagedAssets(index.decode())
        names = assets.scripts + assets.styles
        require(bool(assets.scripts and assets.styles) and all(name.startswith("/assets/") for name in names),
                "React index должен содержать локальные JS/CSS в assets")
        for name in web.namelist():
            if name.startswith(base + "static/") and not name.endswith("/"):
                data = web.read(name)
                require(sentinel.encode() not in data, "Тестовый контрольный маркер попал в статические файлы")
                require(not any(key in data for key in (
                        b"SEARCHAPI_API_KEY", b"GEOAPIFY_API_KEY", b"GIGACHAT_CLIENT_SECRET", b"TRIPMIND_DEV_DB_PASSWORD")),
                        "В статических файлах найдено имя серверного секрета")
        return old, index, {name: web.read(base + "static" + name) for name in names}


@contextmanager
def app(jar, env, log, profile=None):
    port = free_port()
    arguments = ["java", "-jar", str(jar), f"--server.port={port}"]
    if profile:
        arguments.append(f"--spring.profiles.active={profile}")
    with log.open("w") as sink, subprocess.Popen(arguments, stdout=sink, stderr=sink, env=env) as process:
        try:
            until = time.monotonic() + 30
            while time.monotonic() < until and process.poll() is None:
                try:
                    ready = raw(port, "/")[0] == 200
                except OSError:
                    ready = False
                if ready:
                    yield port
                    return
                time.sleep(.15)
            raise RuntimeError("JAR не стартовал:\n" + log.read_text())
        finally:
            if process.poll() is None:
                process.terminate()
                try:
                    process.wait(timeout=12)
                except subprocess.TimeoutExpired:
                    process.kill()


@contextmanager
def database(root, env, password):
    port = free_port()
    data, pw = root / "pg", root / "init-password"
    pw.touch(mode=0o600)
    pw.write_text(password + "\n")
    try:
        run([pg("initdb"), "-D", data, "-A", "scram-sha-256", "-U", "tripmind_dev",
             "--encoding=UTF8", "--no-locale", f"--pwfile={pw}"])
    finally:
        pw.unlink()
    try:
        run([pg("pg_ctl"), "-D", data, "-l", root / "postgres.log", "-o",
             f"-h 127.0.0.1 -p {port} -k {shlex.quote(str(root))}", "-w", "start"])
        run([pg("psql"), "-X", "-q", "-v", "ON_ERROR_STOP=1", "-h", "127.0.0.1",
             "-p", str(port), "-U", "tripmind_dev", "-d", "postgres", "-c", "CREATE DATABASE tripmind_dev;"],
             env={**env, "PGPASSWORD": password})
        yield {**env, "TRIPMIND_DEV_DB_PORT": str(port), "TRIPMIND_DEV_DB_PASSWORD": password}
    finally:
        if (data / "postmaster.pid").exists():
            run([pg("pg_ctl"), "-D", data, "-m", "fast", "-w", "stop"])


def verify_demo(port, expected_index, expected_demo):
    code, _, root = raw(port, "/")
    require(code == 200 and root == expected_index, "Обычный JAR не вернул точный HTML прототипа")
    require(raw(port, "/profile")[0] == 404, "SPA-переадресация включилась в обычном JAR")
    code, media, data = raw(port, "/api/v1/demo/options")
    require(code == 200 and "application/json" in media and json.loads(data) == expected_demo, "Демо API изменилось")
    print("T43: обычный JAR: прежний прототип и три точных демоварианта без PostgreSQL")


def verify_spa(port, index, assets, expected_demo):
    one, two = str(uuid4()), str(uuid4())
    paths = ("/", "/login?next=%2Fprofile", "/profile?tab=history", "/results", f"/results/{one}?mode=history",
             "/walk", f"/walk/{one}", f"/walk/{one}/{two}?source=profile")
    for path in paths:
        code, media, content = raw(port, path)
        require(code == 200 and "text/html" in media and content == index, f"Нет SPA shell: {path}")
    for path, expected in assets.items():
        code, _, content = raw(port, path)
        require(code == 200 and content == expected, f"Ресурс не совпал с JAR: {path}")
    for path in ("/assets/no-such-file.js", "/profile/missing.css", f"/results/{one}.js", "/unknown", "/tripmind-spa.marker"):
        code, _, content = raw(port, path)
        require(code == 404 and content != index, "Неизвестный путь или файл ошибочно получил SPA shell")
    code, media, data = raw(port, "/api/v1/demo/options")
    require(code == 200 and "application/json" in media and json.loads(data) == expected_demo, "SPA подменила демо API")
    code, _, content = raw(port, "/api/never-a-spa-route")
    require(code == 404 and content != index, "Неизвестный API отдал SPA shell")
    guest = Browser(port)
    csrf, _ = me(guest)
    code, _, response = guest.request("POST", "/never-a-spa-route", {"probe": True}, csrf)
    require(code == 404 and isinstance(response, dict), "Неизвестный POST API был подменён SPA")
    print("T43: прямые SPA URL/query/UUID, локальные CSS/JS и отрицательные API/file проверки")


def save_trip(port):
    browser, csrf, credentials, profile = account(port)
    conversation = create(browser, csrf)
    reply = success(post(browser, conversation, csrf, {"text": "Из Москвы в Стамбул", "form": A}), 201)
    accepted = begin(browser, csrf, {**search_body(conversation),
                   "proposalMessageId": reply["assistantMessage"]["id"]})
    search = wait_for(browser, accepted["id"])
    require(search["status"] == "COMPLETED" and len(search["options"]) == 3, "Локальный A не найден")
    chosen = search["options"][1]
    saved = success(browser.request("POST", "/trips", {"searchId": search["id"], "optionId": chosen["id"]}, csrf), 201)
    require(saved["option"]["price"]["total"]["amount"] == 1088, "Выбрана не A2")
    return credentials, profile, conversation, saved, detail(browser, conversation)


def after_restart(port, state, index):
    credentials, profile, conversation, saved, history = state
    browser = Browser(port)
    csrf, _ = me(browser)
    require(require_profile(browser.request("POST", "/auth/login", credentials, csrf), 200) == profile,
            "Аккаунт не восстановился после рестарта")
    me(browser, profile)
    require(success(browser.request("GET", "/trips"), 200) == [saved]
            and detail(browser, conversation) == history, "Профиль или неизменяемый снимок не пережили рестарт")
    path = f"/walk/{saved['sourceSearchId']}/{saved['sourceOptionId']}"
    require(raw(port, path)[2] == index, "Прямая ссылка сохранённой поездки не открыла React")
    print("T43: после остановки JAR и запуска на той же БД новая сессия видит A2 и прежний диалог")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--prototype-jar", type=Path,
                        default=ROOT / "backend/target/tripmind-0.1.0-SNAPSHOT.jar")
    parser.add_argument("--spa-jar", type=Path,
                        default=ROOT / "backend/target/spa/tripmind-0.1.0-SNAPSHOT.jar")
    parser.add_argument("--sentinel", default="tripmind-client-build-probe-not-a-real-secret")
    args = parser.parse_args()
    default_jar, spa_jar = args.prototype_jar.resolve(), args.spa_jar.resolve()
    old, index, assets = inspect(default_jar, spa_jar, args.sentinel)
    demo_js = (ROOT / "frontend/prototype/offline.js").read_text()
    expected_demo = json.loads(demo_js.split("window.offlineExample =", 1)[1].strip().removesuffix(";"))
    env = {k: v for k, v in os.environ.items() if not k.startswith(
        ("TRIPMIND_", "SPRING_", "SEARCHAPI_", "GEOAPIFY_", "GIGACHAT_", "PG"))}
    env.update({"SEARCHAPI_API_KEY": args.sentinel, "GEOAPIFY_API_KEY": args.sentinel,
                "GIGACHAT_CLIENT_SECRET": args.sentinel, "VITE_TEST_SERVER_SECRET": args.sentinel})
    password = secrets.token_urlsafe(32)
    with tempfile.TemporaryDirectory(prefix="tripmind-build-run-") as tmp:
        root = Path(tmp)
        demo_log, web_log, restart_log = (root / name for name in ("demo.log", "dev.log", "restart.log"))
        with app(default_jar, env, demo_log) as port:
            verify_demo(port, old, expected_demo)
        with database(root, env, password) as db_env:
            with app(spa_jar, db_env, web_log, "dev") as port:
                verify_spa(port, index, assets, expected_demo)
                state = save_trip(port)
            with app(spa_jar, db_env, restart_log, "dev") as port:
                after_restart(port, state, index)
        for log in (demo_log, web_log, restart_log, root / "postgres.log"):
            require(all(secret not in log.read_text() for secret in (args.sentinel, password)),
                    "Контрольное значение попало в журнал")
        print("T43: контрольных секретов в статических ресурсах и локальных журналах нет")


if __name__ == "__main__":
    main()
