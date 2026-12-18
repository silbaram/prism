"""Verify two isolated production projects using local boot jars, disposable MySQL and Chromium."""
from contextlib import ExitStack
from datetime import datetime, timezone
from pathlib import Path
import os
import runpy
import secrets
import shutil
import subprocess
import tempfile
from unittest.mock import patch
import urllib.request
from uuid import uuid4

from playwright.sync_api import sync_playwright
from local_workspace import settings
from quickstart import ports, stop, wait_for


ROOT = Path(__file__).resolve().parents[1]


def install(name, reserved, work, stack):
    config = work / name
    mysql, api, admin = reserved
    setup = runpy.run_path(str(work / "init-environment.py"))
    password, reviewer = secrets.token_urlsafe(24), secrets.token_urlsafe(24)
    with patch("getpass.getpass", side_effect=[password, password, reviewer, reviewer]):
        setup["initialize"]("production", config, mysql, project=name, admin=name, approver=name + "-review")
    compose = settings(config, "compose.env")
    docker_env = dict(os.environ, MYSQL_ROOT_PASSWORD=compose["PRISM_DB_ROOT_PASSWORD"],
                      MYSQL_PASSWORD=compose["SPRING_DATASOURCE_PASSWORD"])
    container = subprocess.check_output(["docker", "run", "-d", "--rm", "-e", "MYSQL_DATABASE=prism",
        "-e", "MYSQL_USER=prism", "-e", "MYSQL_PASSWORD", "-e", "MYSQL_ROOT_PASSWORD",
        "-p", f"127.0.0.1:{mysql}:3306", "mysql:8.4"], env=docker_env, text=True).strip()
    stack.callback(subprocess.run, ["docker", "stop", container], check=True, stdout=subprocess.DEVNULL)

    def sql(query, check=True):
        return subprocess.run(["docker", "exec", "-i", "-e", "MYSQL_PWD", container, "mysql",
            "-h127.0.0.1", "-uroot", "-N", "-B", "prism"], input=query, text=True, capture_output=True,
            env=dict(os.environ, MYSQL_PWD=compose["PRISM_DB_ROOT_PASSWORD"]), check=check)

    wait_for(lambda: sql("SELECT 1", False).returncode == 0, name + " DB")
    sql((ROOT / "prism-infrastructure/src/main/resources/schema.sql").read_text())
    sql((ROOT / "docker/app-grants.sql").read_text())
    sql(f"""INSERT INTO experiments(experiment_key,description,goal_event_name,status,traffic_allocation)
           VALUES('{name}-offer','test','paid','ACTIVE',10);
           INSERT INTO variants(experiment_id,name,weight) VALUES(1,'A',50),(1,'B',50);
           INSERT INTO experiment_approval(experiment_id,experiment_key,edit_version,action,allocation,
           summary,requested_by,requested_at,state,version) VALUES(1,'{name}-offer',0,'INCREASE',25,
           '{name}-approval','{name}',UTC_TIMESTAMP(6),'PENDING',0);""")
    base = {key: os.environ[key] for key in ("PATH", "JAVA_HOME", "HOME", "LANG") if key in os.environ}
    checks = []
    for service, port in (("api", api), ("admin", admin)):
        env = dict(base, **settings(config, "database.env"), **settings(config, service + ".env"),
                   SERVER_ADDRESS="127.0.0.1", SERVER_PORT=str(port))
        env["SERVER_SERVLET_SESSION_COOKIE_SECURE"] = "false"
        log = stack.enter_context((config / f"{service}.log").open("w"))
        process = subprocess.Popen(["java", "-Xmx384m", "-jar", work / f"lib/prism-{service}.jar"],
                                   env=env, cwd=config, stdout=log, stderr=subprocess.STDOUT)
        stack.callback(stop, process)
        checks.append((process, log.name, port))

    def ready():
        for process, log_name, port in checks:
            if process.poll() is not None:
                raise RuntimeError(Path(log_name).read_text()[-2000:])
            with urllib.request.urlopen(f"http://127.0.0.1:{port}/readyz", timeout=3) as response:
                if response.status != 200:
                    return False
        return True

    return dict(api=f"http://127.0.0.1:{api}", admin=f"http://127.0.0.1:{admin}", ready=ready,
                sql=lambda query: sql(query).stdout.strip(), reviewer=reviewer, password=password,
                keys=settings(config, "api.env"))


def verify(projects, browser):
    for name, other in (("shop", "news"), ("news", "shop")):
        own, foreign = projects[name], projects[other]
        page = browser.new_page()
        page.set_default_timeout(10000)
        http = page.request
        api, admin = own["api"], own["admin"]

        def auth(project, key):
            return {"X-Prism-Api-Key": project["keys"][key]}

        for target, status in ((own, 200), (foreign, 401)):
            response = http.get(api + "/v1/config", headers=auth(target, "PRISM_API_CONFIG_KEYS"))
            assert response.status == status, response.status
            if status == 200:
                assert name + "-offer" in response.text() and other + "-offer" not in response.text()
        events = dict(events=[dict(eventId=str(uuid4()), type="exposure", experimentKey=name + "-offer",
                      userId="same-user", variant="A", timestamp=datetime.now(timezone.utc).isoformat(), configVersion="a"*64)])
        for target, key, status in ((foreign, "PRISM_API_EVENT_KEYS", 401), (own, "PRISM_API_CONFIG_KEYS", 403),
                                    (own, "PRISM_API_EVENT_KEYS", 200)):
            response = http.post(api + "/v1/events", headers=auth(target, key), data=events)
            assert response.status == status, response.status
            assert own["sql"]("SELECT COUNT(*) FROM log_impression") == ("1" if status == 200 else "0")
        assert http.get(api + "/v1/config", headers=auth(own, "PRISM_API_EVENT_KEYS")).status == 403
        assert http.get(api + "/api/internal/pipeline/diagnostics",
                        headers=auth(foreign, "PRISM_MONITORING_KEYS")).status == 401

        def login(user, secret):
            page.goto(admin + "/login")
            page.fill("#username", user)
            page.fill("#password", secret)
            page.locator("button[type=submit]").click()

        login(other, foreign["password"])
        page.wait_for_url("**/login?error")
        login(name, own["password"])
        page.wait_for_url("**/admin/experiments")
        assert name + "-offer" in page.inner_text("body") and other + "-offer" not in page.inner_text("body")
        page.goto(admin + "/admin/team")
        foreign_cookie = "PRISM_" + foreign["sql"]("SELECT installation_id FROM prism_installation")
        cookie = page.context.cookies(admin)[0]["value"]
        token = page.locator("input[name=_csrf]").first.input_value()
        reply = http.post(foreign["admin"] + "/admin/experiments/1/approval",
                          headers={"Cookie": foreign_cookie + "=" + cookie},
                          form={"_csrf": token, "editVersion": "0", "action": "INCREASE", "allocation": "75"},
                          max_redirects=0)
        assert reply.status == 403 and foreign["sql"]("SELECT COUNT(*) FROM experiment_approval") == "1"
        page.fill("#team-name", "Product")
        page.get_by_role("button", name="팀 생성").click()
        page.fill("#member-name", "analyst")
        page.fill("#member-pass", secrets.token_urlsafe(20))
        page.get_by_role("button", name="팀원 추가").click()
        page.locator("#project-teams strong").filter(has_text="analyst").first.wait_for()
        for width in (390, 1280):
            page.set_viewport_size(dict(width=width, height=930))
            assert page.evaluate("document.documentElement.scrollWidth <= innerWidth")
        page.context.clear_cookies()
        login(name + "-review", own["reviewer"])
        page.wait_for_url("**/admin/experiments")
        page.goto(admin + "/admin/approvals")
        assert name + "-approval" in page.inner_text("body") and other + "-approval" not in page.inner_text("body")
        token = page.locator("input[name=_csrf]").first.input_value()
        cookie = page.context.cookies(admin)[0]["value"]
        for path in ("/admin/experiments/1", "/admin/approvals"):
            reply = http.get(foreign["admin"] + path, headers={"Cookie": foreign_cookie + "=" + cookie}, max_redirects=0)
            assert reply.status == 302 and "/login" in reply.headers["location"]
        previous = foreign["sql"]("SELECT state FROM experiment_approval")
        decision = "/admin/approvals/1/decision"
        reply = http.post(foreign["admin"] + decision, headers={"Cookie": foreign_cookie + "=" + cookie},
                          form={"_csrf": token, "outcome": "APPROVED"}, max_redirects=0)
        assert reply.status == 403 and foreign["sql"]("SELECT state FROM experiment_approval") == previous
        assert own["sql"]("SELECT state FROM experiment_approval") == "PENDING"
        page.get_by_role("button", name="승인하고 반영").click()
        page.wait_for_load_state()
        assert own["sql"]("SELECT state FROM experiment_approval") == "APPROVED"
        page.close()
        print(name, "project isolation and approval verified", flush=True)


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as tmp, ExitStack() as stack:
        work = Path(tmp)
        (work / "lib").mkdir()
        shutil.copyfile(ROOT / "scripts/init-environment.py", work / "init-environment.py")
        for service in ("api", "admin"):
            jar = f"prism-{service}.jar"
            (work / "lib" / jar).symlink_to(ROOT / f"prism-{service}/build/libs" / jar)
        reserved = ports(6)
        projects = {name: install(name, reserved[n:n+3], work, stack) for name, n in (("shop", 0), ("news", 3))}
        for name, project in projects.items():
            wait_for(project["ready"], name)
        with sync_playwright() as pw:
            browser = pw.chromium.launch(executable_path=shutil.which("chromium"))
            verify(projects, browser)
            browser.close()
