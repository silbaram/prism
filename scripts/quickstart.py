"""Disposable, loopback-only Prism checkout demo from the distribution ZIP."""
import argparse
import contextlib
from http.cookiejar import CookieJar
import json
import os
from pathlib import Path
import re
import runpy
import secrets
import shutil
import signal
import socket
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.parse
import urllib.request

ROOT = Path(__file__).resolve().parent


def ports(count):
    with contextlib.ExitStack() as stack:
        sockets = [stack.enter_context(socket.socket()) for _ in range(count)]
        for sock in sockets:
            sock.bind(("127.0.0.1", 0))
        return [sock.getsockname()[1] for sock in sockets]


def wait_for(check, description, timeout=120):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            if check():
                return
        except (urllib.error.URLError, TimeoutError, ConnectionError):
            pass
        time.sleep(1)
    raise RuntimeError(f"Timed out waiting for {description}")


def stop(process):
    process.terminate()
    try:
        process.wait(timeout=25)
    except subprocess.TimeoutExpired:
        process.kill()
        process.wait()


def create_checkout(admin, password):
    session = urllib.request.build_opener(urllib.request.ProxyHandler({}), urllib.request.HTTPCookieProcessor(CookieJar()))

    def submit(path, fields, *, form=None):
        with session.open(admin + (form or path), timeout=20) as page:
            token = re.search(r'name="_csrf"[^>]*value="([^"]+)"', page.read().decode())
        if not token:
            raise RuntimeError(f"양식을 확인할 수 없습니다. {path}")
        body = urllib.parse.urlencode(dict(fields, _csrf=token[1])).encode()
        with session.open(admin + path, body, timeout=20) as reply:
            return urllib.parse.urlsplit(reply.url).path, reply.read().decode()

    submit("/login", dict(username="admin", password=password))
    submit("/admin/features", dict(key="checkout.summary", description="결제 요약",
        parameters=json.dumps({"layout": {"default": "standard", "options": ["standard", "compact", "wide"]}})))
    review, html = submit("/admin/experiments", {
        "key": "checkout-demo", "description": "주문 요약을 간결하게 만들면 구매가 증가할 것이다.",
        "featureKey": "checkout.summary", "goalEventName": "purchase", "next": "preflight",
        "variants[0].name": "A", "variants[0].weight": "50", "variants[0].settingsJson": '{"layout":"standard"}',
        "variants[1].name": "B", "variants[1].weight": "50", "variants[1].settingsJson": '{"layout":"compact"}'
    }, form="/admin/experiments/new")
    version = re.search(r'name="editVersion"[^>]*value="(\d+)"', html)
    if not version or not re.fullmatch(r"/admin/experiments/\d+/preflight", review):
        raise RuntimeError("예제 실험을 만들지 못했습니다.")
    detail = review.removesuffix("/preflight")
    target, _ = submit(detail + "/start", dict(reviewed="true", editVersion=version[1]), form=review)
    if target != detail:
        raise RuntimeError("예제 실험을 시작하지 못했습니다.")
    return admin + detail


def check_order(url):
    origin = url.removesuffix(urllib.parse.urlsplit(url).path)
    client = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    for expected in ("ACCEPTED", "DUPLICATE"):
        for action in ("shown", "purchase"):
            request = urllib.request.Request(url + action, data=b"", headers={"Origin": origin})
            with client.open(request, timeout=10) as reply:
                if not reply.read().decode().endswith(" · " + expected):
                    raise RuntimeError("모의 결제 또는 중복 처리에 실패했습니다.")


def run_demo(work, stack, check):
    db_port, api_port, admin_port = ports(3)
    config = work / "settings"
    runpy.run_path(str(ROOT / "init-environment.py"))["initialize"]("development", config, db_port)

    def settings(name):
        return dict(row.split("=", 1) for row in (config / name).read_text().splitlines())

    env = {name: os.environ[name] for name in ("PATH", "HOME", "JAVA_HOME", "LANG") if name in os.environ}
    password = secrets.token_urlsafe(20)
    admin_jar = ROOT / "lib/prism-admin.jar"
    hashed = subprocess.run(["java", "-jar", admin_jar, "--hash-password"], text=True, check=True,
                            input=password + "\n", stdout=subprocess.PIPE, timeout=30, env=env, cwd=work).stdout.strip()
    if not re.fullmatch(r"\$2[aby]\$\d\d\$[./A-Za-z0-9]{53}", hashed):
        raise RuntimeError("관리자 암호를 준비하지 못했습니다. 배포 ZIP과 JDK 21을 확인하세요.")
    print("1/3  임시 개발 DB를 준비합니다.", flush=True)
    for name in ("compose.yaml", "schema.sql", "app-grants.sql"):
        shutil.copyfile(ROOT / name, work / name)
        (work / name).chmod(0o644)
    db = settings("compose.env")
    # Run only our private Compose project. Ignore unrelated COMPOSE_* overrides and adjacent .env files.
    docker_env = {k: v for k, v in os.environ.items() if not k.startswith("COMPOSE_")}
    docker_env.update(db)
    command = ["docker", "compose", "-f", "compose.yaml", "-p", db["COMPOSE_PROJECT_NAME"]]
    stack.callback(subprocess.run, command + ["down", "--volumes"], cwd=work, env=docker_env, check=True)
    subprocess.run(command + ["up", "-d", "--wait", "--wait-timeout", "180"], cwd=work, env=docker_env, check=True)
    print("2/3  API와 Admin을 시작합니다.", flush=True)
    client = urllib.request.build_opener(urllib.request.ProxyHandler({}))

    def start(name, port, **extra):
        log = stack.enter_context((work / (name + ".log")).open("w"))
        process = subprocess.Popen(["java", "-Xmx384m", "-jar", ROOT / f"lib/prism-{name}.jar"], cwd=work,
            env=dict(env, **settings("database.env"), SERVER_ADDRESS="127.0.0.1", SERVER_PORT=str(port), **extra),
            stdout=log, stderr=subprocess.STDOUT)
        stack.callback(stop, process)
        url = f"http://127.0.0.1:{port}"

        def ready():
            if process.poll() is not None:
                raise RuntimeError(f"{name} 시작에 실패했습니다. JDK 21과 사용 가능한 메모리를 확인하세요.")
            with client.open(url + "/readyz", timeout=3) as response:
                return json.load(response).get("status") == "UP"

        wait_for(ready, name)
        return url

    api = start("api", api_port, **settings("api.env"))
    admin = start("admin", admin_port, PRISM_ADMIN_USERNAME="admin", PRISM_ADMIN_PASSWORD_HASH=hashed,
                  SERVER_SERVLET_SESSION_COOKIE_SECURE="false")
    print("3/3  결제 화면 A/B 실험을 시작합니다.", flush=True)
    detail = create_checkout(admin, password)
    checkout = runpy.run_path(str(ROOT / "examples/checkout.py"))["checkout_server"]
    server, url = checkout(api, settings("client.env")["PRISM_CLIENT_API_KEY"])
    with server:
        if check:
            worker = threading.Thread(target=server.serve_forever, daemon=True)
            worker.start()
            try:
                check_order(url)
                print("모의 노출과 구매를 각각 한 건씩 접수하고 재전송 중복 처리를 확인했습니다.")
            finally:
                server.shutdown()
                worker.join()
        else:
            secret = config / "admin-password"
            secret.write_text(password + "\n")
            secret.chmod(0o600)
            print(f"결제 화면  {url}\n실험 결과  {detail}/events?eventName=purchase\n"
                  f"관리자 계정  admin\n임시 암호 파일  {secret}\n"
                  "결제 화면에서 모의 결제를 누른 뒤 실험 결과를 확인하세요.\n"
                  "Ctrl+C로 종료하면 이번 예제의 DB와 설정이 삭제됩니다.", flush=True)
            server.serve_forever()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true", help="모의 주문과 재전송을 확인한 후 자동으로 종료")
    args = parser.parse_args()
    if sys.version_info < (3, 11) or not all(shutil.which(name) for name in ("java", "docker")):
        parser.error("Python 3.11 이상, JDK 21과 Docker Compose v2가 필요합니다.")
    if not (ROOT / "lib/prism-admin.jar").is_file():
        parser.error("배포 ZIP을 푼 디렉터리의 quickstart.py를 실행하세요.")
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(143))
    try:
        with tempfile.TemporaryDirectory(prefix="prism-demo-") as directory, contextlib.ExitStack() as stack:
            run_demo(Path(directory), stack, args.check)
    except KeyboardInterrupt:
        print("예제를 종료했습니다.")
    except (OSError, RuntimeError, subprocess.SubprocessError) as error:
        parser.exit(1, f"실행 실패  {error}\n")


if __name__ == "__main__":
    main()
