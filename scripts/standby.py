"""Disposable MySQL standby on an operator-selected, isolated Linux drill host."""
import re
import select
import shlex
import subprocess

from quickstart import ports, stop, wait_for


class SshStandby:
    def __init__(self, stack, host, directory, settings, source_port, local_port):
        if not re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9._-]*", host):
            raise ValueError("Expected a trusted SSH host alias")
        self.ssh = ["ssh", "-T", "-o", "BatchMode=yes", "-o", "StrictHostKeyChecking=yes",
                    "-o", "ConnectTimeout=10", "-o", "ExitOnForwardFailure=yes", "-o", "ForwardAgent=no"]
        self.host = host
        self.port, self.source_port = ports(2)
        # Both directions are loopback only. The remote host must keep GatewayPorts disabled.
        forward = ["-L", f"127.0.0.1:{local_port}:127.0.0.1:{self.port}",
                   "-R", f"127.0.0.1:{self.source_port}:127.0.0.1:{source_port}"]
        tunnel = subprocess.Popen([*self.ssh, *forward, host, "echo ready && cat >/dev/null"],
                                  stdin=subprocess.PIPE, stdout=subprocess.PIPE)
        stack.callback(stop, tunnel)
        if not select.select([tunnel.stdout], [], [], 20)[0] or tunnel.stdout.readline() != b"ready\n":
            raise RuntimeError("Could not establish standby tunnels")
        # Never put credentials on an SSH command line. The image owns a fresh anonymous data volume.
        env = (f"MYSQL_ROOT_PASSWORD={settings['PRISM_DB_ROOT_PASSWORD']}\n"
               f"MYSQL_PASSWORD={settings['SPRING_DATASOURCE_PASSWORD']}\n")
        result = self.run("run", "--detach", "--rm", "--network=host", "--env-file=/dev/stdin",
                          "-e", "MYSQL_USER=prism", "-e", "MYSQL_DATABASE=prism", "mysql:8.4",
                          "--bind-address=127.0.0.1", f"--port={self.port}", "--mysqlx=OFF",
                          "--character-set-server=utf8mb4", "--collation-server=utf8mb4_0900_bin",
                          input=env, text=True, stdout=subprocess.PIPE)
        self.container = result.stdout.strip()
        if not re.fullmatch("[a-f0-9]{64}", self.container):
            raise RuntimeError("Unexpected Docker container ID")
        stack.callback(self.run, "stop", self.container, stdout=subprocess.DEVNULL)
        wait_for(self.ready, "remote MySQL to accept application credentials", 180)
        bootstrap = "\n".join((directory / name).read_text() for name in ("schema.sql", "app-grants.sql"))
        self.execute("sh", "-ec", 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot prism',
                     input=bootstrap, text=True)

    def run(self, *args, check=True, **streams):
        return subprocess.run([*self.ssh, self.host, shlex.join(["docker", *args])], check=check, **streams)

    def execute(self, *args, **streams):
        return self.run("exec", "-i", self.container, *args, **streams)

    def ready(self):
        return self.execute("sh", "-ec", 'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql --protocol=TCP '
                            f'-h127.0.0.1 -P{self.port} -u prism prism -e "SELECT 1"',
                            check=False, capture_output=True, timeout=20).returncode == 0
