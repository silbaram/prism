"""Point-in-time recovery with MySQL 8.4's relay log on the disposable replacement DB."""
import re
from concurrent.futures import ThreadPoolExecutor
import threading
import secrets
import subprocess
import time

from quickstart import wait_for


def coordinates(sql):
    file, offset, *_ = sql("SHOW BINARY LOG STATUS").split()
    if not re.fullmatch(r"binlog\.\d+", file) or int(offset) < 4:
        raise ValueError("Invalid MySQL binary log coordinates")
    return file, int(offset)


def backup_coordinates(stream):
    stream.seek(0)
    header = stream.read(16384)
    matches = re.findall(rb"^-- CHANGE REPLICATION SOURCE TO SOURCE_LOG_FILE='(binlog\.\d+)', SOURCE_LOG_POS=(\d+);$", header, re.M)
    if len(matches) != 1 or int(matches[0][1]) < 4:
        raise ValueError("Missing or ambiguous consistent snapshot position")
    return matches[0][0].decode(), int(matches[0][1])


class LiveLedger:
    """A sequential committed prefix lets us distinguish a missing tail from gaps or bad attribution."""
    def __init__(self, event):
        self.event = event
        self.entries = []

    def visit(self):
        user = f"drill-live-{len(self.entries)}"
        identity = dict(experimentKey="release-check", userId=user)
        assignment = self.event("/v1/assign", identity)
        variant, exposure = assignment["variant"], assignment["remoteImpressionId"]
        assert variant in ("A", "B") and assignment["userId"] == user
        self.entries.append((exposure, user, variant, "exposure"))
        self.event("/v1/conversions/exposure", dict(identity, variant=variant, impressionId=exposure, eventName="purchase"))
        self.entries.append((exposure, user, variant, "purchase"))

    def backup(self, dump):
        finished = threading.Event()
        def write():
            while not finished.is_set():
                self.visit()
                finished.wait(.02)

        with ThreadPoolExecutor(max_workers=1) as pool:
            writer = pool.submit(write)
            try:
                start = len(self.entries)
                dump()
                count = len(self.entries) - start
            finally:
                finished.set()
            writer.result()
        assert count > 0, "No acknowledged event overlapped the backup"
        return count

    def reconcile(self, sql):
        rows = sql("""SELECT id,user_id,variant,'exposure',0 FROM log_impression
                WHERE experiment_key='release-check' AND user_id LIKE 'drill-live-%'
            UNION ALL SELECT impression_id,user_id,variant,event_name,1 FROM log_conversion
                WHERE experiment_key='release-check' AND user_id LIKE 'drill-live-%' ORDER BY 1,5""")
        actual = []
        for row in rows.splitlines():
            exposure, user, variant, kind, _ = row.split("\t")
            actual.append((int(exposure), user, variant, kind))
        if actual != self.entries[:len(actual)]:
            raise AssertionError("Unexpected event, gap, duplicate or misattributed purchase in recovered prefix")
        missing = self.entries[len(actual):]
        return dict(acknowledged=len(self.entries), restored=len(actual), lost=len(missing),
                    lost_purchases=sum(row[3] == "purchase" for row in missing))


class RelayArchive:
    """Receive the source binlog before the outage, with the SQL applier stopped."""

    def __init__(self, stack, compose, sql, replacement):
        self.source = sql
        self.target = lambda statement, **options: sql(statement, **replacement, **options)
        standby = replacement.get("standby")
        if standby:
            self.host, self.port = "127.0.0.1", standby.source_port
        else:
            self.host, self.port = "prism-source", 3306
            compose("up", "-d", "--wait", "--wait-timeout", "180", **replacement)
            source = compose("ps", "-q", "mysql", capture_output=True, text=True).stdout.strip()
            network = replacement["instance"] + "_default"
            subprocess.run(["docker", "network", "connect", "--alias", self.host, network, source], check=True)
            stack.callback(subprocess.run, ["docker", "network", "disconnect", network, source], capture_output=True)
        self.password = secrets.token_hex(16)  # MySQL SOURCE_PASSWORD accepts up to 32 characters.
        self.source(f"CREATE USER 'drill'@'%' IDENTIFIED BY '{self.password}' REQUIRE SSL; "
                    "GRANT REPLICATION SLAVE ON *.* TO 'drill'@'%'; FLUSH BINARY LOGS")
        self.start = coordinates(self.source)

    def receive(self, snapshot=None):
        if snapshot is None:
            assert coordinates(self.source) == self.start, "Source changed during backup"
        else:
            self.start = snapshot
        file, pos = self.start
        self.target(f"""SET GLOBAL server_id=2;
            SET GLOBAL replica_parallel_workers=1;
            CHANGE REPLICATION SOURCE TO SOURCE_HOST='{self.host}', SOURCE_PORT={self.port}, SOURCE_USER='drill',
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

    def disconnect(self):
        # Simulate loss of connectivity immediately. Do not wait for the last acknowledged transaction.
        self.target('STOP REPLICA IO_THREAD')
        state = self.status()
        assert state['Replica_IO_Running'] == state['Replica_SQL_Running'] == 'No'
        self.cutoff = self.end = (state['Source_Log_File'], int(state['Read_Source_Log_Pos']))
        if self.cutoff == self.start:
            raise RuntimeError("No new transaction reached the standby")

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
