"""배포 ZIP에서 임시 결제 예제 또는 저장 가능한 로컬 개발 환경을 실행합니다."""
import argparse
import contextlib
import getpass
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
    launch = re.search(r'name="launchVersion"[^>]*value="([a-f0-9]+)"', html)
    if not version or not launch or not re.fullmatch(r"/admin/experiments/\d+/preflight", review):
        raise RuntimeError("예제 실험을 만들지 못했습니다.")
    detail = review.removesuffix("/preflight")
    target, _ = submit(detail + "/start", dict(reviewed="true", editVersion=version[1], launchVersion=launch[1]), form=review)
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


def check_requirements(react):
    required = ["lib/prism-api.jar", "lib/prism-admin.jar", "init-environment.py", "compose.yaml",
                "schema.sql", "app-grants.sql", "examples/checkout.py", "local_workspace.py"]
    missing = [name for name in required if not (ROOT / name).is_file()]
    if missing:
        raise ValueError("배포 ZIP을 모두 풀어 주세요. 누락된 파일  " + ", ".join(missing))
    if sys.version_info < (3, 11):
        raise ValueError("Python 3.11 이상이 필요합니다.")
    checks = [
        (["java", "-version"], r'version "(\d+)', 21, "JDK 21 이상을 PATH에 설정하세요."),
        (["docker", "compose", "version", "--short"], r"^v?(\d+)", 2, "Docker Compose v2 이상이 필요합니다."),
        (["docker", "version", "--format", "{{.Server.Version}}"], r"^(\d+)", 1, "Docker 데몬 실행과 접근 권한을 확인하세요.")
    ]
    if react:
        checks.append((["node", "--version"], r"^v(\d+)", 20, "Node.js 20 이상이 필요합니다."))
    for command, pattern, minimum, message in checks:
        try:
            result = subprocess.run(command, capture_output=True, check=True, text=True, timeout=15)
        except (OSError, subprocess.SubprocessError) as error:
            raise ValueError(message) from error
        version = re.search(pattern, (result.stdout + result.stderr).strip(), re.MULTILINE)
        if not version or int(version[1]) < minimum:
            raise ValueError(message)
    if react and not (ROOT / "prism-js/node_modules/esbuild").is_dir():
        raise ValueError("npm ci --prefix prism-js --ignore-scripts 를 실행하세요.")


def run_demo(work, stack, check, react=False, workspace=None):
    from local_workspace import prepare, settings
    setup = runpy.run_path(str(ROOT / "init-environment.py"))
    config = workspace or work / "settings"
    if workspace:
        api_port, admin_port = prepare(config, stack, setup["initialize"], ports)
        credentials = settings(config, "admin.env")
    else:
        db_port, api_port, admin_port = ports(3)
        setup["initialize"]("development", config, db_port)
        password = secrets.token_urlsafe(20)
        credentials = dict(PRISM_ADMIN_USERNAME="admin", PRISM_ADMIN_PASSWORD_HASH=setup["hash_password"](password))
    credentials["SERVER_SERVLET_SESSION_COOKIE_SECURE"] = "false"
    env = {name: os.environ[name] for name in ("PATH", "HOME", "JAVA_HOME", "LANG") if name in os.environ}
    print("1/3  개발 DB를 준비합니다.", flush=True)
    for name in ("compose.yaml", "schema.sql", "app-grants.sql"):
        shutil.copyfile(ROOT / name, work / name)
        (work / name).chmod(0o644)
    db = settings(config, "compose.env")
    # Run only our private Compose project. Ignore unrelated COMPOSE_* overrides and adjacent .env files.
    docker_env = {k: v for k, v in os.environ.items() if not k.startswith("COMPOSE_")}
    docker_env.update(db)
    command = ["docker", "compose", "-f", "compose.yaml", "-p", db["COMPOSE_PROJECT_NAME"]]
    shutdown = ["down"] if workspace else ["down", "--volumes"]
    stack.callback(subprocess.run, command + shutdown, cwd=work, env=docker_env, check=True)
    subprocess.run(command + ["up", "-d", "--wait", "--wait-timeout", "180"], cwd=work, env=docker_env, check=True)
    print("2/3  API와 Admin을 시작합니다.", flush=True)
    client = urllib.request.build_opener(urllib.request.ProxyHandler({}))

    services = {}

    def start(name, port, **extra):
        log = stack.enter_context((work / (name + ".log")).open("w"))
        process = subprocess.Popen(["java", "-Xmx384m", "-jar", ROOT / f"lib/prism-{name}.jar"], cwd=work,
            env=dict(env, **settings(config, "database.env"), SERVER_ADDRESS="127.0.0.1", SERVER_PORT=str(port), **extra),
            stdout=log, stderr=subprocess.STDOUT)
        stack.callback(stop, process)
        services[name] = process
        url = f"http://127.0.0.1:{port}"

        def ready():
            if process.poll() is not None:
                raise RuntimeError(f"{name} 시작에 실패했습니다. JDK 21과 사용 가능한 메모리를 확인하세요.")
            with client.open(url + "/readyz", timeout=3) as response:
                return json.load(response).get("status") == "UP"

        wait_for(ready, name)
        return url

    api = start("api", api_port, **settings(config, "api.env"))
    admin = start("admin", admin_port, **credentials)
    if workspace:
        (config / "initialized").touch()
        print(f"3/3  로컬 개발 환경이 준비됐습니다.\nAdmin  {admin}/login\n관리자 계정  admin\n"
              f"PRISM_API_URL  {api}\n서버용 키 파일  {config / 'client.env'}\n"
              "Ctrl+C로 중지한 뒤 같은 명령을 실행하면 기존 실험을 이어갑니다.", flush=True)
        while True:
            for name, process in services.items():
                if process.poll() is not None:
                    raise RuntimeError(f"{name} 프로세스가 종료됐습니다. 개발 환경을 다시 실행하세요.")
            time.sleep(1)
    print("3/3  결제 화면 A/B 실험을 시작합니다.", flush=True)
    detail = create_checkout(admin, password)
    key = settings(config, "client.env")["PRISM_CLIENT_API_KEY"]
    if react:
        node = subprocess.Popen(["node", ROOT / "prism-js/example/server.js"], cwd=work,
                                env=dict(env, PRISM_API_URL=api, PRISM_CLIENT_API_KEY=key),
                                stdout=subprocess.PIPE, text=True)
        stack.callback(stop, node)
        url = node.stdout.readline().strip()
        if not re.fullmatch(r"http://127\.0\.0\.1:\d+/[0-9a-f-]+/", url):
            raise RuntimeError("React 결제 예제를 시작할 수 없습니다.")
    else:
        checkout = runpy.run_path(str(ROOT / "examples/checkout.py"))["checkout_server"]
        server, url = checkout(api, key)
        stack.enter_context(server)
        if check:
            threading.Thread(target=server.serve_forever, daemon=True).start()
            stack.callback(server.shutdown)
    if check:
        check_order(url)
        print("모의 노출과 구매를 각각 한 건씩 접수하고 재전송 중복 처리를 확인했습니다.")
        return
    secret = config / "admin-password"
    secret.write_text(password + "\n")
    secret.chmod(0o600)
    print(f"결제 화면  {url}\n실험 결과  {detail}/events?eventName=purchase\n"
          f"관리자 계정  admin\n임시 암호 파일  {secret}\n"
          "결제 화면에서 모의 결제를 누른 뒤 실험 결과를 확인하세요.\n"
          "Ctrl+C로 종료하면 이번 예제의 DB와 설정이 삭제됩니다.", flush=True)
    if react:
        if node.wait():
            raise RuntimeError("React 결제 예제가 중단되었습니다.")
    else:
        server.serve_forever()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true", help="모의 주문과 재전송을 확인한 후 자동으로 종료")
    parser.add_argument("--react", action="store_true", help="Node.js와 React로 결제 예제 실행")
    parser.add_argument("--workspace", type=Path, help="실험을 유지할 로컬 개발 설치 폴더. 처음에는 새 경로 지정")
    parser.add_argument("--doctor", action="store_true", help="설치 파일과 실행 환경만 점검")
    args = parser.parse_args()
    if args.workspace and (args.react or args.check):
        parser.error("--workspace는 빈 개발 환경을 사용합니다. 임시 예제의 --react, --check와 함께 사용할 수 없습니다.")
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(143))
    try:
        check_requirements(args.react)
        if args.doctor:
            print("설치 파일과 필수 도구를 확인했습니다. DB와 서비스는 시작하지 않았습니다.")
            return
        with tempfile.TemporaryDirectory(prefix="prism-demo-") as directory, contextlib.ExitStack() as stack:
            run_demo(Path(directory), stack, args.check, args.react, args.workspace)
    except KeyboardInterrupt:
        print("개발 환경을 종료했습니다.")
    except (getpass.GetPassWarning, EOFError):
        parser.error("관리자 암호를 설정할 대화형 터미널이 필요합니다.")
    except (KeyError, TypeError):
        parser.error("개발 환경 설정 파일의 필수 항목을 확인하세요.")
    except (OSError, RuntimeError, ValueError, subprocess.SubprocessError) as error:
        parser.exit(1, f"실행 실패  {error}\n")


if __name__ == "__main__":
    main()
