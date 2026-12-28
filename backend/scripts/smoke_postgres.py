"""Проверка demo/dev/test на локальной PostgreSQL без Docker и рабочей БД.

Сначала соберите JAR (mvn -f backend/pom.xml package). Для запуска нужен
Python 3.9+ и PostgreSQL в PATH либо путь к его bin в переменной PG_BIN.
"""
import json
import os
import secrets
import shlex
import shutil
import signal
import socket
import subprocess
import tempfile
import time
from pathlib import Path
from urllib.request import urlopen

from check_conversation_http import after_restart, start_conversations
from check_identity_http import check_identity
from check_search_http import after_crash_and_partial, before_crash, check_a, check_failure
from check_profile_regression_http import check_degraded_walk, check_profile_regression, prepare_for_restart
from check_transfer_http import check_transfer
from check_trips_http import after_trips_restart, check_trips


ROOT = Path(__file__).resolve().parents[2]
JAR = ROOT / "backend/target/tripmind-0.1.0-SNAPSHOT.jar"
PORTS = set()


def require(condition, detail):
    if not condition:
        raise RuntimeError(detail)


def free_port():
    # После закрытия сокета порт кратковременно свободен; при конфликте
    # процесс завершится с диагностикой, а не подключится к чужой БД.
    while True:
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", 0))
            port = sock.getsockname()[1]
        if port not in PORTS:
            PORTS.add(port)
            return port


def pg(tool):
    if os.getenv("PG_BIN"):
        return str(Path(os.environ["PG_BIN"]) / tool)
    cmd = shutil.which(tool)
    if not cmd:
        raise RuntimeError(f"{tool} не найден: укажите PG_BIN")
    return cmd


def run(args, **kwargs):
    result = subprocess.run(args, text=True, capture_output=True, timeout=60, **kwargs)
    if result.returncode:
        raise RuntimeError(f"{args[0]}: {result.stderr or result.stdout}")
    return result.stdout.strip()


def check_app(profile, env, logfile, offline, probe=None, crash=False):
    port = free_port()
    args = ["java", "-jar", str(JAR), f"--server.port={port}"]
    if profile:
        args.append(f"--spring.profiles.active={profile}")
    with logfile.open("w") as log, subprocess.Popen(args, env=env, stdout=log, stderr=log) as app:
        try:
            wait_until = time.monotonic() + 30
            while time.monotonic() < wait_until and app.poll() is None:
                try:
                    with urlopen(f"http://127.0.0.1:{port}/", timeout=1) as page:
                        require(page.status == 200 and "TripMind" in page.read().decode(),
                                "GET / не вернул страницу TripMind")
                    with urlopen(f"http://127.0.0.1:{port}/api/v1/demo/options", timeout=1) as response:
                        require(response.status == 200 and json.load(response) == offline,
                                "Ответ демо-API отличается от offline.js")
                    if probe is not None:
                        probe(port)
                    return logfile.read_text()
                except OSError:
                    time.sleep(0.2)
            raise RuntimeError(logfile.read_text())
        finally:
            if app.poll() is None:
                app.kill() if crash else app.terminate()
                try:
                    app.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    app.kill()


def check_database(profile, root, base_env, offline):
    port = free_port()
    role = f"tripmind_{profile}"
    password = secrets.token_urlsafe(32)
    data = root / f"pg-{profile}"
    pglog = root / f"postgres-{profile}.log"
    pwfile = root / f"{profile}.password"
    pwfile.touch(mode=0o600)
    pwfile.write_text(password + "\n")
    try:
        run([pg("initdb"), "-D", data, "-A", "scram-sha-256", "-U", role,
             "--encoding=UTF8", "--no-locale", f"--pwfile={pwfile}"])
    finally:
        pwfile.unlink()
    try:
        run([pg("pg_ctl"), "-D", data, "-l", pglog,
             "-o", f"-h 127.0.0.1 -p {port} -k {shlex.quote(str(root))}",
             "-w", "start"])

        def sql(query, database=role):
            return run([pg("psql"), "-X", "-A", "-t", "-q", "-v", "ON_ERROR_STOP=1",
                        "-h", "127.0.0.1", "-p", str(port), "-d", database, "-U", role],
                       input=query, env={**base_env, "PGPASSWORD": password})

        sql(f"CREATE DATABASE {role};", database="postgres")
        require(sql("SELECT to_regclass('public.flyway_schema_history') IS NULL;") == "t",
                f"{role}: БД не пуста")
        prefix = f"TRIPMIND_{profile.upper()}_DB"
        app_env = {**base_env, f"{prefix}_PORT": str(port), f"{prefix}_PASSWORD": password}
        conversation_state = []
        probe = (lambda app_port: conversation_state.append(start_conversations(app_port, sql))) if profile == "test" else None
        log = check_app(profile, app_env, root / f"{profile}.log", offline, probe=probe)
        history_query = (
            "SELECT installed_rank, version, success, installed_on, checksum "
            "FROM flyway_schema_history ORDER BY installed_rank;"
        )
        history = sql(history_query)
        require([line.split("|")[1:3] for line in history.splitlines()] == [["0", "t"], ["1", "t"], ["2", "t"], ["3", "t"], ["4", "t"], ["5", "t"], ["6", "t"]],
                f"{role}: {history}\n{log}")
        tables = sql("SELECT tablename FROM pg_tables WHERE schemaname = 'public' ORDER BY tablename;")
        require(set(tables.splitlines()) == {"flyway_schema_history", "users", "conversations",
                "messages", "search_jobs", "search_options", "walks", "saved_trips", "place_registry"}, tables)
        trip_state = []
        profile_state = []

        def checks_after_restart(app_port):
            check_identity(app_port)
            after_restart(app_port, conversation_state[0])
            check_a(app_port, sql)
            trip_state.append(check_trips(app_port, sql))
            profile_state.extend(prepare_for_restart(check_transfer(app_port, sql)))
        check_app(profile, app_env, root / f"{profile}-restart.log", offline,
                  probe=checks_after_restart if profile == "test" else None)
        require(sql(history_query) == history, f"{role}: история Flyway изменилась после перезапуска")
        print(f"{profile}: 8 таблиц; V0–V6 применены; при повторном запуске 0 миграций; оба HTTP-адреса 200")
        if profile == "test":
            crash_state = []
            crash_env = {**app_env, "TRIPMIND_TEST_SEARCH_QUEUE_DELAY_MS": "1000",
                         "TRIPMIND_TEST_SEARCH_RUN_DELAY_MS": "4500"}
            def before_test_crash(app_port):
                after_trips_restart(app_port, trip_state[0])
                check_profile_regression(app_port, profile_state, sql)
                crash_state.append(before_crash(app_port))
            check_app(profile, crash_env, root / "search-crash.log", offline,
                      probe=before_test_crash, crash=True)
            for identifier, expected in zip(crash_state[0][3:], ("RUNNING", "PENDING")):
                require(sql(f"SELECT status FROM search_jobs WHERE id = '{identifier}';") == expected,
                        f"До восстановления в БД не осталось {expected}")
            walk_http = os.environ.get("TRIPMIND_SMOKE_CHECK_WALK_HTTP") == "1"
            partial_env = {**app_env, "TRIPMIND_TEST_SEARCH_FIXTURE": "APARTMENTS_DOWN",
                           "TRIPMIND_TEST_WALK_ROUTING_UNAVAILABLE": "true" if walk_http else "false"}

            def recovery_and_degraded_walk(app_port):
                after_crash_and_partial(app_port, crash_state[0])
                if walk_http:
                    check_degraded_walk(app_port)
            check_app(profile, partial_env, root / "search-recovery.log", offline, probe=recovery_and_degraded_walk)
            failed_env = {**app_env, "TRIPMIND_TEST_SEARCH_FIXTURE": "FAIL_ALL"}
            check_app(profile, failed_env, root / "search-failed.log", offline, probe=check_failure)
            sql((ROOT / "backend/scripts/check_domain_constraints.sql").read_text())
            print("test: дубли email, номера реплики и закладки отклонены; снимки пережили очистку выдачи")
            maven_result = run(["mvn", "-o", "-B", "-ntp", "-f", ROOT / "backend/pom.xml",
                                "-Dtest=OwnedResourcesPostgresTest", "test"],
                               env={**app_env, "TRIPMIND_RUN_OWNER_DB_TESTS": "1"})
            require("Tests run: 1, Failures: 0, Errors: 0, Skipped: 0" in maven_result, maven_result)
            print("test: JPA-права изолируют два аккаунта и двух гостей; чужие объекты 404, личные списки 401")
    finally:
        if (data / "postmaster.pid").exists():
            run([pg("pg_ctl"), "-D", data, "-m", "fast", "-w", "stop"])


def main():
    if not JAR.is_file():
        raise SystemExit("Сначала соберите JAR: mvn -f backend/pom.xml package")
    offline_js = (ROOT / "frontend/prototype/offline.js").read_text()
    offline = json.loads(offline_js.split("window.offlineExample =", 1)[1].strip().removesuffix(";"))
    require(len(offline["options"]) == 3, "В offline.js должно быть три варианта")

    env = {k: v for k, v in os.environ.items()
           if not k.startswith(("TRIPMIND_", "SPRING_", "SEARCHAPI_", "GEOAPIFY_", "PG"))}
    with tempfile.TemporaryDirectory(prefix="tripmind-smoke-") as tmp:
        root = Path(tmp)
        log = check_app(None, env, root / "demo.log", offline)
        require('"demo"' in log and "HikariPool" not in log and "Flyway" not in log, log)
        print("demo: без БД и ключей; оба HTTP-адреса 200, все 3 варианта совпали с offline.js")
        for profile in ("dev", "test"):
            check_database(profile, root, env, offline)


def terminate(_signum, _frame):
    raise KeyboardInterrupt


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, terminate)
    try:
        main()
    except KeyboardInterrupt:
        raise SystemExit(130) from None
