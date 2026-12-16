"""One private, restartable development installation from a Prism distribution."""
import fcntl
import json
import os
import re
import socket
import subprocess


def settings(directory, name):
    path = directory / name
    if path.is_symlink() or path.stat().st_mode & 0o077:
        raise ValueError(f"{name} 파일의 접근 권한을 확인하세요. 소유자만 읽고 쓸 수 있어야 합니다.")
    return dict(row.split("=", 1) for row in path.read_text().splitlines())


def prepare(directory, stack, initialize, ports):
    marker = directory / "prism-local.json"
    fresh = not directory.exists()
    if fresh:
        db_port, api_port, admin_port = ports(3)
        initialize("development", directory, db_port, admin="admin")
    if (directory.is_symlink() or not directory.is_dir() or
            directory.stat().st_uid != os.getuid() or directory.stat().st_mode & 0o077):
        raise ValueError("본인만 접근 가능한 개발 설치 폴더를 사용하세요.")
    handle = os.open(directory, os.O_DIRECTORY | os.O_RDONLY)
    stack.callback(os.close, handle)
    try:
        fcntl.flock(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError as error:
        raise ValueError("이 개발 환경은 이미 실행 중입니다.") from error

    if not fresh and (not marker.is_file() or marker.is_symlink()):
        raise ValueError("새 폴더 경로 또는 --workspace로 만든 개발 설치 폴더를 지정하세요.")
    database = settings(directory, "database.env")
    compose = settings(directory, "compose.env")
    installation = database["PRISM_INSTALLATION_ID"]
    if fresh:
        with (directory / "client.env").open("a") as client:
            client.write(f"PRISM_API_URL=http://127.0.0.1:{api_port}\n")
        with marker.open("x") as out:
            json.dump(dict(installation=installation, api=api_port, admin=admin_port), out)
    saved = json.loads(marker.read_text())
    db_port = int(compose["PRISM_MYSQL_PORT"])
    api_port, admin_port = saved["api"], saved["admin"]
    if (database["PRISM_ENVIRONMENT"] != "development" or not re.fullmatch(r"[0-9a-f]{24}", installation)
            or saved["installation"] != installation or compose["COMPOSE_PROJECT_NAME"] != "prism-development-" + installation
            or not database["SPRING_DATASOURCE_URL"].startswith(f"jdbc:mysql://127.0.0.1:{db_port}/prism?")
            or not all(type(p) is int and 1 <= p <= 65535 for p in (db_port, api_port, admin_port))
            or len({db_port, api_port, admin_port}) != 3):
        raise ValueError("개발 설치 ID, DB 주소와 포트 설정이 일치하지 않습니다.")
    client = settings(directory, "client.env")
    if (client["PRISM_API_URL"] != f"http://127.0.0.1:{api_port}" or
            client["PRISM_CLIENT_API_KEY"] != settings(directory, "api.env")["PRISM_API_KEYS"]):
        raise ValueError("개발 환경의 client.env와 API 설정이 일치하지 않습니다.")
    if (directory / "initialized").exists():
        # Never silently replace an existing experiment history with a fresh Docker volume.
        volume = compose["COMPOSE_PROJECT_NAME"] + "_mysql-data"
        if subprocess.run(["docker", "volume", "inspect", volume], capture_output=True, timeout=15).returncode:
            raise ValueError("저장된 MySQL 볼륨을 찾지 못했습니다. Docker 연결과 백업을 확인하세요.")
    for port in (api_port, admin_port):
        with socket.socket() as sock:
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            try:
                sock.bind(("127.0.0.1", port))
            except OSError as error:
                raise ValueError(f"로컬 포트 {port} 사용 중입니다. 기존 프로세스를 확인하세요.") from error
    return api_port, admin_port
