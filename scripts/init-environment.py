"""Create private, non-overwriting settings for one Prism installation on Linux."""
import argparse
import getpass
import os
import re
import subprocess
import warnings
from pathlib import Path
import secrets


def hash_password(password):
    if not password.strip() or len(password.encode("utf-8")) > 72 or any(c in password for c in "\r\n\0"):
        raise ValueError("암호는 줄바꿈 없이 UTF-8 기준 1~72바이트로 입력하세요.")
    jar = Path(__file__).resolve().parent / "lib/prism-admin.jar"
    env = {k: os.environ[k] for k in ("PATH", "HOME", "JAVA_HOME", "LANG") if k in os.environ}
    try:
        result = subprocess.run(["java", "-jar", jar, "--hash-password"], input=password + "\n",
                                encoding="utf-8", env=env, capture_output=True, check=True, timeout=30)
    except (OSError, subprocess.SubprocessError) as error:
        raise ValueError("암호를 처리하지 못했습니다. 배포 ZIP과 JDK 21을 확인하세요.") from error
    hashed = result.stdout.strip()
    if not re.fullmatch(r"\$2[aby]\$\d\d\$[./A-Za-z0-9]{53}", hashed):
        raise ValueError("관리자 암호 해시를 확인할 수 없습니다.")
    return hashed


def admin_settings(stage, admin, approver):
    if admin is None and approver is None:
        return None
    if admin is None or (stage == "production") != (approver is not None):
        raise ValueError("운영은 --admin과 --approver를 함께 지정하세요. 그 외 환경에서는 --admin만 지정하세요.")
    if any(not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_.@-]{0,99}", name) for name in (admin, approver) if name is not None):
        raise ValueError("계정명은 영문 또는 숫자로 시작하며 영문, 숫자, _, ., @, - 조합으로 최대 100자입니다.")
    if approver and admin.casefold() == approver.casefold():
        raise ValueError("관리자와 승인자는 별도 계정이 필요합니다.")

    def prompt(role):
        with warnings.catch_warnings():
            warnings.simplefilter("error", getpass.GetPassWarning)
            password = getpass.getpass(f"{role} 암호 입력  ")
            if getpass.getpass(f"{role} 암호 확인  ") != password:
                raise ValueError("두 암호가 일치하지 않습니다.")
            return password

    password = prompt("관리자")
    fields = dict(PRISM_ADMIN_USERNAME=admin, PRISM_ADMIN_PASSWORD_HASH=hash_password(password),
                  SERVER_SERVLET_SESSION_COOKIE_SECURE="true")
    if approver:
        approval = prompt("승인자")
        if password == approval:
            raise ValueError("관리자와 승인자 암호는 달라야 합니다.")
        fields.update(PRISM_ADMIN_APPROVER_USERNAME=approver, PRISM_ADMIN_APPROVER_PASSWORD_HASH=hash_password(approval))
    return fields


def initialize(stage, directory, port, *, admin=None, approver=None, project="default"):
    if not re.fullmatch(r"[a-z][a-z0-9-]{0,31}", project):
        raise ValueError("프로젝트 키는 소문자로 시작하며 소문자, 숫자, 하이픈 조합으로 최대 32자입니다.")
    if not 1 <= port <= 65535:
        raise ValueError("Invalid MySQL port")
    if directory.exists():
        raise FileExistsError(directory)
    accounts = admin_settings(stage, admin, approver)
    directory.mkdir(mode=0o700)
    installation = secrets.token_hex(12)
    password = secrets.token_hex(32)
    binding = f"{project}.{stage}.{installation}"

    def token(purpose):
        prefix = f"prism.{binding}.{purpose}." if project != "default" else ""
        return prefix + secrets.token_hex(32)

    key = token("sdk")

    def write(name, **fields):
        with os.fdopen(os.open(directory / name, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w") as file:
            for field, value in fields.items():
                file.write(f"{field}={value}\n")

    write("compose.env", COMPOSE_PROJECT_NAME=f"prism-{stage}-{installation}", PRISM_MYSQL_PORT=port,
          PRISM_DB_ROOT_PASSWORD=secrets.token_hex(32), SPRING_DATASOURCE_PASSWORD=password)
    write("database.env", PRISM_PROJECT=project, PRISM_ENVIRONMENT=stage, PRISM_INSTALLATION_ID=installation,
          SPRING_DATASOURCE_USERNAME="prism", SPRING_DATASOURCE_PASSWORD=password,
          SPRING_DATASOURCE_URL=f"jdbc:mysql://127.0.0.1:{port}/prism?connectionTimeZone=UTC"
                                "&forceConnectionTimeZoneToSession=true&preserveInstants=true&connectionCollation=utf8mb4_0900_bin")
    api = dict(PRISM_API_KEYS=key)
    if project != "default":
        for purpose, setting in (("config", "PRISM_API_CONFIG_KEYS"), ("events", "PRISM_API_EVENT_KEYS"),
                                 ("monitor", "PRISM_MONITORING_KEYS")):
            api[setting] = token(purpose)
            field = "PRISM_MONITORING_API_KEY" if purpose == "monitor" else "PRISM_CLIENT_API_KEY"
            write(f"{purpose}.env", **{field: api[setting]})
    write("api.env", **api)
    write("client.env", PRISM_CLIENT_API_KEY=key)
    if accounts:
        if project != "default":
            accounts.update(PRISM_ADMIN_BINDING=binding, SERVER_SERVLET_SESSION_COOKIE_NAME="PRISM_" + installation)
        write("admin.env", **accounts)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("stage", choices=["development", "staging", "production"])
    parser.add_argument("directory", type=Path, help="New directory outside the repository")
    parser.add_argument("--mysql-port", type=int, default=3306)
    parser.add_argument("--project", default="default", help="격리할 프로젝트 키. 예시 checkout")
    parser.add_argument("--admin", help="관리자 계정명. 암호를 대화형으로 입력하여 admin.env 생성")
    parser.add_argument("--approver", help="운영 승인자 계정명")
    args = parser.parse_args()
    try:
        initialize(args.stage, args.directory, args.mysql_port, admin=args.admin, approver=args.approver, project=args.project)
    except (getpass.GetPassWarning, EOFError):
        parser.error("암호를 안전하게 입력할 수 있는 터미널에서 실행하세요.")
    except FileExistsError:
        parser.error("Choose a new directory. Existing installation settings will not be replaced.")
    except ValueError as error:
        parser.error(str(error))
    print(f"Created {args.stage} settings in {args.directory}.")
    print("admin.env 생성 완료. HTTPS로 접속하세요." if args.admin else "Configure admin.env separately.")
