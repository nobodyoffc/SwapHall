"""Small update for the Ubuntu user service. Configuration and journals stay in place."""
import argparse
import fcntl
import hashlib
import http.client
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import time

PATCH = Path(__file__).resolve().parent
HOME = Path.home()
BASE = HOME / "swaphall-monitor"
UNIT = "swaphall-monitor.service"
JARS = ("swaphall.jar", "swaphall-report.jar")
FILES = JARS + ("SHA256SUMS", "BUILD.json")


def carried_libs(source):
    """Runtime libraries shipped with an update or saved for rollback, as lib/NAME."""
    folder = source / "lib"
    if folder.is_symlink() or not folder.is_dir():
        return ()
    return tuple(sorted("lib/" + f.name for f in folder.glob("*.jar")))


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def service(action):
    if action == "start":
        # Deliberate restarts must not run into the unit's limit on repeated starts.
        subprocess.run(["systemctl", "--user", "reset-failed", UNIT], check=False, timeout=70)
    subprocess.run(["systemctl", "--user", action, UNIT], check=True, timeout=70)


def wait_ready(port, mode, updated):
    for _ in range(30):
        conn = http.client.HTTPConnection("127.0.0.1", port, timeout=1)
        try:
            conn.request("GET", "/monitor")
            response = conn.getresponse()
            if response.status == 200:
                info = json.loads(response.read(256*1024))
                require(info.get("readOnly") is True and info.get("tradingEnabled") is False
                        and info.get("mode") == mode, "Unexpected monitor mode")
                require(not updated or info.get("diagnosticsVersion") == 2, "Unexpected monitor version")
                service("is-active")
                print("Read-only monitor reachable.", info.get("state"), flush=True)
                return
        except (OSError, http.client.HTTPException):
            pass
        finally:
            conn.close()
        time.sleep(1)
    raise RuntimeError("No response from the local monitor")


def copy_current(files):
    saved = Path(tempfile.mkdtemp(dir=BASE, prefix="saved-jars-"))
    for name in files:
        if (BASE/name).is_file():
            (saved/name).parent.mkdir(exist_ok=True)
            shutil.copyfile(BASE/name, saved/name)
    print("Previous application files saved in", saved, flush=True)
    return saved


def swap(source, files):
    # Prepare all files before the atomic replacements. Never replace the data directory.
    with tempfile.TemporaryDirectory(dir=BASE) as tmp:
        for name in files:
            if (source/name).is_file() and not (source/name).is_symlink():
                (Path(tmp)/name).parent.mkdir(exist_ok=True)
                shutil.copyfile(source/name, Path(tmp)/name)
        for name in files:
            if (Path(tmp)/name).exists():
                os.replace(Path(tmp)/name, BASE/name)
            elif name in ("swaphall-report.jar", "BUILD.json") and (BASE/name).exists():
                (BASE/name).unlink()  # Older versions predate the reporter and the build record.


def run(args):
    subprocess.run(["sha256sum", "--quiet", "-c", "SHA256SUMS"], cwd=PATCH, check=True)
    carried = carried_libs(Path(args.rollback).resolve() if args.rollback else PATCH)
    files = FILES + carried
    with tempfile.NamedTemporaryFile("w", dir=BASE, suffix=".sha256") as runtime:
        # Every library this update does not replace must match the release exactly.
        runtime.write("".join(line for line in (PATCH/"RUNTIME.sha256").read_text().splitlines(True)
                              if line[66:].strip() not in carried))
        runtime.flush()
        subprocess.run(["sha256sum", "--quiet", "-c", runtime.name], cwd=BASE, check=True)
    require(all(not (BASE/f).is_symlink() for f in files), "Unexpected symlink in application files")
    require((BASE/"swaphall.jar").is_file() and (BASE/"SHA256SUMS").is_file(), "Missing existing installation")
    unit_dir = subprocess.check_output(
        ["systemctl", "--user", "show", UNIT, "--property=WorkingDirectory", "--value"], text=True).strip()
    require(unit_dir and Path(unit_dir).resolve() == BASE.resolve(), "Unexpected service directory")
    if not args.rollback:
        service("is-active")
    settings = json.loads((BASE/"config/monitor.json").read_text())
    mode, port = settings["mode"], settings["port"]
    require(mode in ("PROVIDERS", "WATCH") and type(port) is int and 1024 <= port <= 65535,
            "Invalid monitor configuration")
    source = PATCH
    if args.rollback:
        source = Path(args.rollback).resolve()
        require(source.parent == BASE.resolve() and source.name.startswith("saved-jars-") and
                all((source/f).is_file() for f in ("swaphall.jar","SHA256SUMS")), "Invalid rollback directory")
    with tempfile.TemporaryDirectory(dir=BASE) as tmp:
        stage = Path(tmp)
        if carried:
            (stage/"lib").mkdir()
            for lib in (BASE/"lib").iterdir():
                (stage/"lib"/lib.name).symlink_to(lib)
        else:
            (stage/"lib").symlink_to(BASE/"lib", target_is_directory=True)
        replaced = JARS + carried + ("BUILD.json",)
        for name in replaced:
            if (source/name).is_file():
                if (stage/name).is_symlink():
                    (stage/name).unlink()
                shutil.copyfile(source/name,stage/name)
        if args.rollback:
            shutil.copyfile(source/"SHA256SUMS",stage/"SHA256SUMS")
        else:
            lines = [line for line in (BASE/"SHA256SUMS").read_text().splitlines() if line[66:] not in replaced]
            lines += [digest(stage/name)+"  "+name for name in replaced if (stage/name).is_file()]
            (stage/"SHA256SUMS").write_text("\n".join(lines)+"\n")
        subprocess.run(["/usr/bin/java",f"-Djava.io.tmpdir={stage}","-jar",stage/"swaphall.jar","--check-monitor",BASE/"config"],check=True)
        if (stage/"swaphall-report.jar").exists() and (BASE/"data"/(mode.lower()+"-metrics.db")).is_file():
            report = ["/usr/bin/java",f"-Djava.io.tmpdir={stage}","-jar",stage/"swaphall-report.jar","--data",BASE/"data","--hours","1","--json"]
            if mode == "WATCH":
                report.append("--watch")
            subprocess.run(report,stdout=subprocess.DEVNULL,check=True)
        print("Preflight passed.",flush=True)
        if args.check:
            return
        previous = copy_current(files)
        try:
            service("stop")
            swap(stage, files)
            service("start")
            wait_ready(port,mode,not args.rollback)
        except (Exception, KeyboardInterrupt):
            print("Update failed. Restoring previous application files.",file=sys.stderr)
            service("stop")
            swap(previous, files)
            service("start")
            wait_ready(port,mode,False)
            raise


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check",action="store_true",help="Verify the update without restarting the service")
    parser.add_argument("--rollback",metavar="SAVED_DIR",help="Use a saved application version")
    args = parser.parse_args()
    uid = os.getuid()
    require(uid != 0,"Run as the ordinary service user without sudo")
    os.umask(0o077)
    runtime = Path("/run/user")/str(uid)
    require(runtime.is_dir() and runtime.stat().st_uid == uid,"Log in directly as the service user")
    os.environ["XDG_RUNTIME_DIR"] = str(runtime)
    for name in ("SYSTEMD_BUS_ADDRESS","DBUS_SESSION_BUS_ADDRESS"):
        os.environ.pop(name,None)
    if (runtime/"bus").is_socket():
        os.environ["DBUS_SESSION_BUS_ADDRESS"] = "unix:path="+str(runtime/"bus")
    directory = os.open(BASE,os.O_DIRECTORY | os.O_RDONLY)
    try:
        fcntl.flock(directory,fcntl.LOCK_EX | fcntl.LOCK_NB)
        run(args)
    finally:
        os.close(directory)


if __name__ == "__main__":
    try:
        main()
    except Exception as error:
        print("Could not complete the update.", error, file=sys.stderr)
        sys.exit(1)
