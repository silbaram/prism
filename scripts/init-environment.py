"""Create private, non-overwriting settings for one Prism installation on Linux."""
import argparse
import os
from pathlib import Path
import secrets


def initialize(stage, directory, port):
    if not 1 <= port <= 65535:
        raise ValueError("Invalid MySQL port")
    directory.mkdir(mode=0o700)
    installation = secrets.token_hex(12)
    password = secrets.token_hex(32)
    key = secrets.token_hex(32)

    def write(name, **fields):
        with os.fdopen(os.open(directory / name, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w") as file:
            for field, value in fields.items():
                file.write(f"{field}={value}\n")

    write("compose.env", COMPOSE_PROJECT_NAME=f"prism-{stage}-{installation}", PRISM_MYSQL_PORT=port,
          PRISM_DB_ROOT_PASSWORD=secrets.token_hex(32), SPRING_DATASOURCE_PASSWORD=password)
    write("database.env", PRISM_ENVIRONMENT=stage, PRISM_INSTALLATION_ID=installation,
          SPRING_DATASOURCE_USERNAME="prism", SPRING_DATASOURCE_PASSWORD=password,
          SPRING_DATASOURCE_URL=f"jdbc:mysql://127.0.0.1:{port}/prism?connectionTimeZone=UTC"
                                "&forceConnectionTimeZoneToSession=true&preserveInstants=true&connectionCollation=utf8mb4_0900_bin")
    write("api.env", PRISM_API_KEYS=key)
    write("client.env", PRISM_CLIENT_API_KEY=key)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("stage", choices=["development", "staging", "production"])
    parser.add_argument("directory", type=Path, help="New directory outside the repository")
    parser.add_argument("--mysql-port", type=int, default=3306)
    args = parser.parse_args()
    try:
        initialize(args.stage, args.directory, args.mysql_port)
    except FileExistsError:
        parser.error("Choose a new directory. Existing installation settings will not be replaced.")
    except ValueError as error:
        parser.error(str(error))
    print(f"Created {args.stage} settings in {args.directory}. Configure admin.env separately.")
