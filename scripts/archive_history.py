"""Read-only export of a closed Prism experiment's analytics to a private SQLite file."""
import argparse
from contextlib import closing
from datetime import datetime, timedelta, timezone
import hashlib
import json
import os
from pathlib import Path
import re
import sqlite3
import subprocess
import tempfile


# Fixed column lists keep the analytical export independent of schema column order.
TABLES = {
    "experiments": ("id experiment_key goal_event_name status updated_at ends_at", "id=@id"),
    "variants": ("id experiment_id name weight settings_json", "experiment_id=@id"),
    "analysis_plans": ("experiment_id control_variant outcome_hours lateness_hours segments_json cuped_enabled "
                       "baseline_cutoff baseline_metric sample_design_json primary_metric metric_direction "
                       "metric_name metric_numerator metric_denominator metric_version "
                       "revenue_currency created_at", "experiment_id=@id"),
    "log_impression": ("id experiment_key variant user_id timestamp event_id received_at", "experiment_key=@key"),
    "log_conversion": ("id experiment_key variant user_id impression_id event_name timestamp event_id received_at amount_minor "
                       "currency item_count refunded_minor", "experiment_key=@key"),
    "revenue_refund": ("event_id purchase_id amount_minor occurred_at",
                       "purchase_id IN (SELECT id FROM log_conversion WHERE experiment_key=@key)"),
    "experiment_page_views": ("id impression_id experiment_key variant user_id session_id occurred_at path entry_path "
                              "referrer_host utm_source utm_medium utm_campaign", "experiment_key=@key"),
    "analysis_observations": ("id experiment_id user_id variant exposure_id exposed_at outcome_ends_at matures_at "
                              "segments_json baseline_value invalid_reason outcome_value outcome_denominator finalized_at", "experiment_id=@id"),
}
# Check the same counts and minor currency units independently in MySQL and in the exported database.
METRICS = {
    "variants": ("name,weight", "COUNT(*)"),
    "analysis_plans": ("experiment_id", "COUNT(*)"),
    "log_impression": ("variant", "COUNT(*), COUNT(DISTINCT user_id)"),
    "log_conversion": ("variant,event_name,currency", "COUNT(*), COUNT(DISTINCT user_id), "
                       "COALESCE(SUM(amount_minor),0), COALESCE(SUM(item_count),0), SUM(refunded_minor)"),
    "revenue_refund": ("", "COUNT(*), COALESCE(SUM(amount_minor),0)"),
    "experiment_page_views": ("variant", "COUNT(*), COUNT(DISTINCT user_id)"),
    "analysis_observations": ("variant", "COUNT(*), COUNT(outcome_value), COALESCE(SUM(outcome_value),0), COALESCE(SUM(outcome_denominator),0)"),
}
ACTIVITY = {"log_impression": "timestamp", "log_conversion": "timestamp", "experiment_page_views": "occurred_at",
            "revenue_refund": "occurred_at", "analysis_observations": "finalized_at"}


class ExactSum:
    """MySQL SUM(BIGINT) is decimal. SQLite's built-in SUM would overflow a signed 64-bit total."""
    def __init__(self):
        self.total = 0

    def step(self, value):
        if value is not None:
            self.total += value

    def finalize(self):
        # SQLite can return arbitrarily large integers as text without rounding.
        return str(self.total)


def metric_query(table, source):
    group, values = METRICS[table]
    columns = (group + "," if group else "") + values
    fields = f"JSON_ARRAY('metric','{table}',{columns})" if source else columns.replace("SUM(", "exact_sum(")
    where = " WHERE " + TABLES[table][1] if source else ""
    return f"SELECT {fields} FROM {table}{where}" + (" GROUP BY " + group if group else "")


def snapshot_sql(experiment, cutoff):
    if type(experiment) is not int or experiment < 1 or cutoff.tzinfo is None:
        raise ValueError("Expected a positive experiment ID and UTC cutoff")
    stamp = cutoff.astimezone(timezone.utc).strftime("%Y-%m-%d %H:%M:%S.%f")
    queries = [
        "SET time_zone='+00:00'", "SET TRANSACTION ISOLATION LEVEL REPEATABLE READ",
        "START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY",
        f"SET @id={experiment}, @cutoff=CAST('{stamp}' AS DATETIME(6))",
        "SET @key=(SELECT experiment_key FROM experiments WHERE id=@id AND status='ENDED' "
        "AND updated_at < @cutoff AND (ends_at IS NULL OR ends_at < @cutoff))",
    ]
    blocked = [f"EXISTS (SELECT 1 FROM {table} WHERE {TABLES[table][1]} AND ({field} IS NULL OR {field}>=@cutoff))"
               for table, field in ACTIVITY.items()]
    queries += ["SET @eligible=(@key IS NOT NULL AND NOT (" + " OR ".join(blocked) + "))",
                "SET @key=IF(@eligible,@key,NULL), @id=IF(@eligible,@id,NULL)",
                f"SELECT JSON_ARRAY('snapshot',stage,installation_id,project_key,'{stamp}',UTC_TIMESTAMP(6)) "
                "FROM prism_installation WHERE id=1 AND @eligible"]
    for table, (columns, where) in TABLES.items():
        queries.append(f"SELECT JSON_ARRAY('{table}',{','.join(columns.split())}) FROM {table} WHERE {where}")
        if table in METRICS:
            queries.append(metric_query(table, True))
    queries += ["COMMIT", "SELECT JSON_ARRAY('complete')"]
    return ";\n".join(queries) + ";\n"


def validate(db, expected):
    experiments = db.execute("SELECT id, experiment_key, status FROM experiments").fetchall()
    if len(experiments) != 1 or experiments[0][2] != "ENDED":
        raise ValueError("Experiment is active, too recent, missing or has pending observations")
    experiment_id, experiment_key, _ = experiments[0]
    for table in ("variants", "analysis_plans", "analysis_observations"):
        if db.execute(f"SELECT 1 FROM {table} WHERE experiment_id IS NOT ? LIMIT 1", (experiment_id,)).fetchone():
            raise ValueError(f"Wrong experiment in {table}")
    for table in ("log_impression", "log_conversion", "experiment_page_views"):
        if db.execute(f"SELECT 1 FROM {table} WHERE experiment_key IS NOT ? LIMIT 1", (experiment_key,)).fetchone():
            raise ValueError(f"Wrong experiment in {table}")
    if db.execute("""SELECT 1 FROM log_impression i LEFT JOIN variants v ON v.name=i.variant
                     WHERE v.id IS NULL LIMIT 1""").fetchone():
        raise ValueError("Exposure has no matching variant")
    for table, key in (("log_conversion", "impression_id"), ("experiment_page_views", "impression_id"),
                       ("analysis_observations", "exposure_id")):
        if db.execute(f"""SELECT 1 FROM {table} e LEFT JOIN log_impression i ON i.id=e.{key}
                AND i.user_id=e.user_id AND i.variant=e.variant WHERE i.id IS NULL LIMIT 1""").fetchone():
            raise ValueError(f"Invalid exposure attribution in {table}")
    if db.execute("""SELECT 1 FROM revenue_refund r LEFT JOIN log_conversion c ON c.id=r.purchase_id
                     WHERE c.id IS NULL OR c.amount_minor IS NULL LIMIT 1""").fetchone():
        raise ValueError("Refund has no matching purchase")
    if db.execute("""SELECT 1 FROM revenue_refund r JOIN log_conversion c ON c.id=r.purchase_id
                     WHERE r.amount_minor <= 0 OR r.occurred_at < c.timestamp
                        OR c.refunded_minor > c.amount_minor LIMIT 1""").fetchone():
        raise ValueError("Invalid refund amount or occurrence time")
    db.execute("CREATE INDEX refunds_by_purchase ON revenue_refund(purchase_id)")
    if db.execute("""SELECT 1 FROM log_conversion c WHERE c.refunded_minor <>
            COALESCE((SELECT SUM(amount_minor) FROM revenue_refund WHERE purchase_id=c.id),0) LIMIT 1""").fetchone():
        raise ValueError("Refund total differs from purchase")
    db.create_aggregate("exact_sum", 1, ExactSum)
    for table, (group, _) in METRICS.items():
        keys = len(group.split(",")) if group else 0
        actual = {row[:keys] + tuple(map(int, row[keys:])) for row in db.execute(metric_query(table, False))}
        if actual != expected[table]:
            raise ValueError(f"Archive metrics differ for {table}")


def write_snapshot(rows, db):
    db.execute("CREATE TABLE snapshot(stage,installation_id,project_key,cutoff_utc,exported_utc)")
    inserts = {"snapshot": "INSERT INTO snapshot VALUES(?,?,?,?,?)"}
    for table, (names, _) in TABLES.items():
        fields = names.split()
        columns = [fields[0] + (" INTEGER PRIMARY KEY" if fields[0] == "id" and table != "analysis_observations"
                                else " PRIMARY KEY"), *fields[1:]]
        db.execute(f"CREATE TABLE {table} ({','.join(columns)})")
        inserts[table] = f"INSERT INTO {table} VALUES({','.join('?' for _ in fields)})"
    expected = {table: set() for table in METRICS}
    counts = dict.fromkeys(inserts, 0)
    complete = False
    for line in rows:
        table, *data = json.loads(line)
        if complete:
            raise ValueError("Unexpected rows after end marker")
        if table == "complete":
            complete = True
        elif table == "metric":
            expected[data[0]].add(tuple(data[1:]))
        else:
            db.execute(inserts[table], data)
            counts[table] += 1
    if not complete:
        raise ValueError("Incomplete MySQL snapshot")
    validate(db, expected)
    if counts["snapshot"] != 1:
        raise ValueError("Installation identity missing")
    db.commit()
    if db.execute("PRAGMA integrity_check").fetchone() != ("ok",):
        raise ValueError("Archive integrity check failed")
    return counts


def export(command, experiment, cutoff, output):
    if output.exists():
        raise FileExistsError(output)
    # No overwrite and no partially written destination, including on a failed MySQL connection.
    with tempfile.TemporaryDirectory(dir=output.parent) as directory, tempfile.TemporaryFile() as sql:
        path = Path(directory) / "history.sqlite"
        path.touch(mode=0o600)
        sql.write(snapshot_sql(experiment, cutoff).encode())
        sql.seek(0)
        with closing(sqlite3.connect(path)) as db, subprocess.Popen(command, stdin=sql, stdout=subprocess.PIPE) as process:
            try:
                counts = write_snapshot(process.stdout, db)
            except BaseException:
                process.terminate()
                raise
            if process.wait() != 0:
                raise RuntimeError("MySQL export failed")
        with path.open("rb") as stream:
            digest = hashlib.file_digest(stream, "sha256").hexdigest()
        os.link(path, output)
        return dict(sha256=digest, bytes=path.stat().st_size, counts=counts)


def client(container, config=None):
    flags = ["--batch", "--raw", "--skip-column-names", "--quick", "--default-character-set=utf8mb4", "prism"]
    if container:
        if not re.fullmatch("[a-zA-Z0-9][a-zA-Z0-9_.-]*", container):
            raise ValueError("Invalid container")
        return ["docker", "exec", "-i", container, "sh", "-ec",
                'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql -u prism "$@"', "mysql", *flags]
    return ["mysql", f"--defaults-file={config.resolve(strict=True)}", *flags]


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    source = parser.add_mutually_exclusive_group(required=True)
    source.add_argument("--container", help="MySQL container from the Prism Compose installation")
    source.add_argument("--mysql-config", type=Path, help="MySQL client configuration with read-only credentials")
    parser.add_argument("--experiment-id", type=int, required=True)
    parser.add_argument("--days", type=int, required=True, help="Minimum inactive days before export")
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    if not 1 <= args.days <= 36500:
        parser.error("--days must be between 1 and 36500")
    try:
        result = export(client(args.container, args.mysql_config), args.experiment_id,
                        datetime.now(timezone.utc) - timedelta(days=args.days), args.output)
    except (OSError, ValueError, RuntimeError, sqlite3.Error) as error:
        parser.exit(1, f"Archive failed: {error}\n")
    print(json.dumps(result))
