"""Настоящий Chrome со свежей локальной PostgreSQL для T17 и T18.

Из корня TripMind, после сборки JAR и frontend:
    PG_BIN=/путь/к/postgresql/bin python3 frontend/test/run-bookmarks-postgres.py
    PG_BIN=/путь/к/postgresql/bin python3 frontend/test/run-bookmarks-postgres.py --t18 docs/checks/t18

Нужны обычный Node 24 в PATH, Java и Google Chrome. База, порт и пароль
создаются на этот запуск. Не подключается к существующей БД.
"""
import argparse, json, os, secrets, shlex, shutil, subprocess, sys, tempfile, time, uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from threading import Thread
from urllib.request import urlopen
root = Path(__file__).resolve().parents[2]
sys.path.insert(0,str(root/"backend/scripts"))
import smoke_postgres as helper
args_parser = argparse.ArgumentParser(description="Изолированный запуск B-сценариев TripMind")
args_parser.add_argument("--t18", type=Path, metavar="SCREENSHOTS", help="Перезапуск и 4 снимка T18")
args_parser.add_argument("--t28", action="store_true", help="Добавить браузерную проверку выдачи T28")
args_parser.add_argument("--t40", action="store_true", help="Реальный диалог с утренней заменой и без неё")
args = args_parser.parse_args()
screens = args.t18.resolve() if args.t18 else None
if screens:
    screens.mkdir(parents=True, exist_ok=True)

# Не наследуем ключи интеграций и сетевые настройки владельца.
runtime_vars = ("PATH", "HOME", "TMPDIR", "JAVA_HOME", "LANG", "LC_ALL", "LC_CTYPE",
                "TRIPMIND_CHROME_PATH", "NODE_USE_SYSTEM_CA")
env = {key: os.environ[key] for key in runtime_vars if key in os.environ}


class EgressGuard(BaseHTTPRequestHandler):
    def reject(self):
        self.server.attempts += 1
        self.send_response(502)
        self.end_headers()

    do_CONNECT = do_GET = do_HEAD = do_POST = do_PUT = do_DELETE = do_PATCH = reject

    def log_message(self, *unused):
        pass

if "PG_BIN" in os.environ:
    env["PG_BIN"]=os.environ["PG_BIN"]
front = root/"frontend"
if not helper.JAR.is_file():
    raise SystemExit("Сначала соберите JAR: mvn -f backend/pom.xml package")
if not (front/"dist/index.html").is_file():
    raise SystemExit("Сначала соберите клиент: cd frontend && pnpm run build")
offline=json.loads((front/"prototype/offline.js").read_text().split("window.offlineExample =",1)[1].strip().removesuffix(";"))
with tempfile.TemporaryDirectory(prefix="tripmind-real-planner-") as workspace:
    scratch=Path(workspace)
    shutil.copy2(helper.JAR, scratch/"tripmind.jar")
    helper.JAR=scratch/"tripmind.jar"
    restart_state = scratch / "account.json"
    guard = ThreadingHTTPServer(("127.0.0.1", 0), EgressGuard)
    guard.attempts = 0
    guard_thread = Thread(target=guard.serve_forever, daemon=True)
    guard_thread.start()
    guard_port = guard.server_address[1]
    guard_env = {
        "JAVA_TOOL_OPTIONS": f"-Dhttp.proxyHost=127.0.0.1 -Dhttp.proxyPort={guard_port} "
                             f"-Dhttps.proxyHost=127.0.0.1 -Dhttps.proxyPort={guard_port} "
                             "-Dhttp.nonProxyHosts=localhost|127.*|[::1]",
        "HTTP_PROXY": f"http://127.0.0.1:{guard_port}",
        "HTTPS_PROXY": f"http://127.0.0.1:{guard_port}",
        "NO_PROXY": "127.0.0.1,localhost",
    }
    db=scratch/"postgres"
    pg_port=helper.free_port()
    password=secrets.token_urlsafe(32)
    pwfile=scratch/"secret"
    pwfile.touch(mode=0o600)
    pwfile.write_text(password+"\n")
    try:
        helper.run([helper.pg("initdb"),"-D",db,"-A","scram-sha-256","-U","tripmind_test",
            "--encoding=UTF8","--no-locale",f"--pwfile={pwfile}"],env=env)
    finally:
        pwfile.unlink()
    try:
        helper.run([helper.pg("pg_ctl"),"-D",db,"-l",scratch/"pg.log","-o",
            f"-h 127.0.0.1 -p {pg_port} -k {shlex.quote(str(scratch))}","-w","start"],env=env)
        psql=[helper.pg("psql"),"-X","-A","-t","-q","-v","ON_ERROR_STOP=1",
            "-h","127.0.0.1","-p",str(pg_port),"-U","tripmind_test"]
        pg_env={**env,"PGPASSWORD":password}
        helper.run([*psql,"-d","postgres"],input="CREATE DATABASE tripmind_test;",env=pg_env)
        def run_browser(app_port, after_restart=False, dialogue_case=None):
            front_port=helper.free_port()
            origin=f"http://127.0.0.1:{front_port}"
            log=scratch/(f"vite-dialogue-{dialogue_case}.log" if dialogue_case else "vite-restarted.log" if after_restart else "vite.log")
            with log.open("w") as out:
                vite=subprocess.Popen(["node","node_modules/vite/bin/vite.js","preview","--port",str(front_port),"--strictPort"],
                    cwd=front,stdin=subprocess.DEVNULL,stdout=out,stderr=subprocess.STDOUT,
                    env={**env,"TRIPMIND_API_TARGET":f"http://127.0.0.1:{app_port}"})
                try:
                    for _ in range(100):
                        if vite.poll() is not None: raise RuntimeError(log.read_text())
                        try:
                            with urlopen(origin,timeout=1) as page:
                                assert page.status==200
                            break
                        except OSError:
                            time.sleep(.1)
                    else: raise RuntimeError(log.read_text())
                    test_env = {**env, "TRIPMIND_TEST_URL": origin}
                    if screens:
                        test_env.update(TRIPMIND_T18_STATE_FILE=str(restart_state),
                                        TRIPMIND_T18_SCREENSHOTS=str(screens))
                    if dialogue_case:
                        test_env["TRIPMIND_DIALOGUE_CASE"] = dialogue_case
                        subprocess.run(["node", "--test", "test/dialogue.test.mjs"], cwd=front,
                                       env=test_env, check=True, timeout=120)
                        return
                    if after_restart:
                        subprocess.run(["node", "--test", "test/acceptance-restart.test.mjs"], cwd=front,
                                       env=test_env, check=True, timeout=120)
                        return
                    prune=scratch/"prune"
                    prune.mkdir()
                    tests=["test/bookmarks.test.mjs","test/profile.test.mjs","test/results-integration.test.mjs",
                        "test/results-polling.test.mjs","test/planner.test.mjs","test/browser.test.mjs"]
                    if args.t28:
                        tests.extend(["test/t28-results.test.mjs", "test/t28-states.test.mjs"])
                    if args.t40:
                        tests.append("test/walk.test.mjs")
                    with subprocess.Popen(["node","--test",*tests],cwd=front,
                        env={**test_env,"TRIPMIND_T17_PRUNE_DIR":str(prune)}) as chrome:
                        request=prune/"request-id"
                        ack=prune/"deleted-id"
                        deadline=time.monotonic()+120
                        while chrome.poll() is None:
                            if time.monotonic()>deadline:
                                chrome.terminate()
                                raise RuntimeError("Chrome tests exceeded deadline")
                            if request.exists() and not ack.exists():
                                raw=request.read_text().strip()
                                if not raw:
                                    time.sleep(.05)
                                    continue
                                ident=str(uuid.UUID(raw))
                                assert ident==raw
                                owned=helper.run([*psql,"-d","tripmind_test"],input=
                                    f"SELECT count(*) FROM saved_trips WHERE source_search_id = '{ident}';",env=pg_env)
                                assert owned=="1",owned
                                deleted=helper.run([*psql,"-d","tripmind_test"],input=
                                    f"DELETE FROM search_jobs WHERE id = '{ident}' RETURNING id;",env=pg_env)
                                assert deleted==ident,deleted
                                ack.write_text(ident)
                            time.sleep(.05)
                        if chrome.returncode!=0:
                            raise subprocess.CalledProcessError(chrome.returncode,chrome.args)
                        assert ack.exists(),"Missing snapshot pruning check"
                finally:
                    vite.terminate()
                    try: vite.wait(timeout=8)
                    except subprocess.TimeoutExpired: vite.kill(); vite.wait()
        app_env = {**env, **guard_env, "TRIPMIND_TEST_DB_PORT": str(pg_port), "TRIPMIND_TEST_DB_PASSWORD": password}
        helper.check_app("test", app_env, scratch/"spring.log", offline, probe=run_browser)
        if screens:
            assert restart_state.is_file(), "Нет контрольного состояния после выхода"
            # check_app уже полностью завершил первый процесс JVM. База продолжает жить.
            helper.check_app("test", app_env, scratch/"spring-restarted.log", offline,
                             probe=lambda port: run_browser(port, after_restart=True))
            for name in ("date-error.png", "comparison.png", "profile-trips.png", "profile-history.png"):
                assert (screens/name).stat().st_size > 1000, name
        if args.t40:
            slow = {**app_env, "TRIPMIND_TEST_SEARCH_RUN_DELAY_MS": "1350"}
            helper.check_app("test", slow, scratch/"spring-dialogue.log", offline,
                             probe=lambda port: run_browser(port, dialogue_case="available"))
            helper.check_app("test", {**slow, "TRIPMIND_TEST_SEARCH_FIXTURE": "NO_MORNING_REPLACEMENT"},
                             scratch/"spring-dialogue-no-morning.log", offline,
                             probe=lambda port: run_browser(port, dialogue_case="no-morning"))
        assert guard.attempts == 0, f"Исходящие HTTP(S)-попытки Spring: {guard.attempts}"
        print("Spring: 0 внешних HTTP(S)-попыток по локальному прокси; браузер: 0 внешних HTTP(S)-запросов в A/B и в C режима T18")
        actual=helper.run([*psql,"-d","tripmind_test"],
            input="""SELECT (SELECT count(*) FROM conversations), (SELECT count(*) FROM messages),
                (SELECT count(*) FROM search_jobs);""",env=pg_env)
        expected_counts = (10, 30, 5) if screens else (7, 20, 5)
        if args.t28:
            expected_counts = tuple(a + b for a, b in zip(expected_counts, (1, 8, 4)))
        if args.t40:
            expected_counts = tuple(a + b for a, b in zip(expected_counts, (3, 26, 5)))
        assert tuple(map(int, actual.split("|"))) == expected_counts, actual
        print(f"PostgreSQL: диалоги|реплики|оставшиеся поиски = {actual}")
    finally:
        if (db/"postmaster.pid").exists(): helper.run([helper.pg("pg_ctl"),"-D",db,"-m","fast","-w","stop"],env=env)
        guard.shutdown()
        guard.server_close()
        guard_thread.join(timeout=5)
