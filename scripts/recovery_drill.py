"""Point-in-time recovery with MySQL 8.4's relay log on the disposable replacement DB."""
import re
import secrets
import subprocess
import time

from quickstart import wait_for


def coordinates(sql):
    file, offset, *_ = sql("SHOW BINARY LOG STATUS").split()
    if not re.fullmatch(r"binlog\.\d+", file) or int(offset) < 4:
        raise ValueError("Invalid MySQL binary log coordinates")
    return file, int(offset)


class RelayArchive:
    """Receive the source binlog before the outage, with the SQL applier stopped."""

    def __init__(self, stack, compose, sql, replacement):
        self.source = sql
        self.target = lambda statement, **options: sql(statement, **replacement, **options)
        compose("up", "-d", "--wait", "--wait-timeout", "180", **replacement)
        source = compose("ps", "-q", "mysql", capture_output=True, text=True).stdout.strip()
        # Connect only the disposable DBs. Neither port is published outside loopback.
        subprocess.run(["docker", "network", "connect", "--alias", "prism-source",
                        replacement["instance"] + "_default", source], check=True)
        stack.callback(subprocess.run, ["docker", "network", "disconnect", replacement["instance"] + "_default", source],
                       capture_output=True)
        self.password = secrets.token_hex(16)  # MySQL SOURCE_PASSWORD accepts up to 32 characters.
        self.source(f"CREATE USER 'drill'@'%' IDENTIFIED BY '{self.password}' REQUIRE SSL; "
                    "GRANT REPLICATION SLAVE ON *.* TO 'drill'@'%'; FLUSH BINARY LOGS")
        self.start = coordinates(self.source)

    def receive(self):
        # The private fixture has no other writers. Refuse an ambiguous snapshot boundary.
        assert coordinates(self.source) == self.start, "Source changed during backup"
        file, pos = self.start
        self.target(f"""SET GLOBAL server_id=2;
            SET GLOBAL replica_parallel_workers=1;
            CHANGE REPLICATION SOURCE TO SOURCE_HOST='prism-source', SOURCE_USER='drill',
            SOURCE_PASSWORD='{self.password}', SOURCE_SSL=1, SOURCE_LOG_FILE='{file}', SOURCE_LOG_POS={pos};
            START REPLICA IO_THREAD""")
        wait_for(lambda: self.status()['Replica_IO_Running'] == 'Yes', 'binlog receiver', 30)

    def status(self):
        raw = self.target(r"SHOW REPLICA STATUS\G", column_names=True)
        state = dict(line.strip().split(': ', 1) for line in raw.splitlines() if ': ' in line.strip())
        for name in ('Last_IO_Errno', 'Last_SQL_Errno'):
            if state[name] != '0':
                raise RuntimeError(f"MySQL replication failure {name}={state[name]}")
        return state

    def seal(self, cutoff):
        end = coordinates(self.source)
        assert self.start[0] != cutoff[0] and end != cutoff, "Missing log rotation or post-cutoff write"

        def complete():
            state = self.status()
            assert state['Replica_SQL_Running'] == 'No'
            return (state['Source_Log_File'], int(state['Read_Source_Log_Pos'])) == end

        wait_for(complete, 'the post-cutoff transaction in the relay log', 30)
        self.target('STOP REPLICA IO_THREAD')
        assert complete(), "Relay log does not end at the expected transaction"
        self.cutoff = cutoff
        self.end = end

    def replay(self):
        started = time.monotonic()
        file, pos = self.cutoff
        self.target(f"START REPLICA SQL_THREAD UNTIL SOURCE_LOG_FILE='{file}', SOURCE_LOG_POS={pos}")
        wait_for(lambda: self.status()['Replica_SQL_Running'] == 'No', 'replay up to the target transaction', 60)
        state = self.status()
        assert (state['Relay_Source_Log_File'], int(state['Exec_Source_Log_Pos'])) == self.cutoff
        assert state['Replica_IO_Running'] == 'No'
        self.target('RESET REPLICA ALL')
        return dict(start=self.start, cutoff=self.cutoff, received_through=self.end,
                    replay_seconds=round(time.monotonic() - started, 2))
