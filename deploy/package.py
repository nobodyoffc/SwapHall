"""Package only the declared runtime classpath, public samples and the Ubuntu user service.

Records which SwapHall and Freeverse commits produced the release in BUILD.json. Refuses to
package uncommitted sources or an FC-JDK jar that does not match the Freeverse checkout,
unless --allow-dirty is given, in which case BUILD.json says so.
"""
import argparse
import hashlib
import io
import json
from pathlib import Path
import re
import subprocess
import tarfile
import zipfile

project = Path(__file__).resolve().parents[1]
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("out", nargs="?", type=Path, default=project / "target")
parser.add_argument("--freeverse", type=Path, default=project.parent / "Freeverse")
parser.add_argument("--allow-dirty", action="store_true",
                    help="package anyway and mark the build as not reproducible")
args = parser.parse_args()
out = args.out
out.mkdir(parents=True, exist_ok=True)


def git(repo, *command):
    return subprocess.run(["git", "-C", str(repo), *command], capture_output=True, text=True,
                          check=True, timeout=10).stdout.strip()


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def newest(folder):
    return max((f.stat().st_mtime for f in folder.rglob("*") if f.is_file()), default=0)


problems = []
hall_dirty = git(project, "status", "--porcelain", "--", "pom.xml", "src", "deploy", "examples", "LICENSE")
if hall_dirty:
    problems.append("SwapHall has uncommitted changes:\n" + hall_dirty)
fcjdk = args.freeverse / "FC-JDK"
built = fcjdk / "target/FC-JDK-1.0-SNAPSHOT.jar"
shipped = project / "target/lib/FC-JDK-1.0-SNAPSHOT.jar"
free_dirty = git(args.freeverse, "status", "--porcelain", "--", "FC-JDK", "pom.xml")
if free_dirty:
    problems.append("Freeverse FC-JDK has uncommitted changes:\n" + free_dirty)
if not built.is_file() or built.stat().st_mtime < newest(fcjdk / "src/main"):
    problems.append("FC-JDK jar is missing or older than its sources. Rebuild and install it from Freeverse.")
elif sha(built) != sha(shipped):
    problems.append("target/lib FC-JDK differs from the Freeverse build. Install FC-JDK, then rerun mvn -o package.")
for jar in ("target/swaphall.jar", "target/swaphall-report.jar"):
    built_jar = project / jar
    if not built_jar.is_file() or built_jar.stat().st_mtime < newest(project / "src/main"):
        problems.append(jar + " is missing or older than its sources. Run mvn -o package first.")
if problems and not args.allow_dirty:
    raise SystemExit("Refusing to package:\n- " + "\n- ".join(problems))
build = {
    "swapHall": {"commit": git(project, "rev-parse", "HEAD"), "dirty": bool(hall_dirty)},
    "freeverse": {"commit": git(args.freeverse, "rev-parse", "HEAD"), "dirty": bool(free_dirty)},
    "fcJdkSha256": sha(shipped),
    "reproducible": not problems,
}
build_json = (json.dumps(build, indent=2, sort_keys=True) + "\n").encode()
main = project / "target/swaphall.jar"
with zipfile.ZipFile(main) as z:
    manifest = z.read("META-INF/MANIFEST.MF").decode().replace("\r\n ", "")
    assert "org/freecash/swaphall/Monitor.class" in z.namelist()
    assert "org/freecash/swaphall/BchMonitor.class" in z.namelist()
libs = manifest.split("Class-Path: ")[1].splitlines()[0].split()
assert libs and all(re.fullmatch(r"lib/[a-zA-Z0-9._+-]+\.jar", lib) for lib in libs)
report = project / "target/swaphall-report.jar"
with zipfile.ZipFile(report) as z:
    header = z.read("META-INF/MANIFEST.MF").decode().replace("\r\n ", "")
    assert "Main-Class: org.freecash.swaphall.ProviderReport" in header
    assert header.split("Class-Path: ")[1].splitlines()[0].split() == libs
files = {"swaphall.jar":main, "swaphall-report.jar":report, "README.md":project/"README.md", "LICENSE":project/"LICENSE"}
for name in ("install-user.sh","swaphall-monitor.service","UBUNTU.md","REFERENCE.md"):
    files[name]=project/"deploy"/name
for name in ("monitor.json","hall.json","fch.json","bch.json","ordering-vectors.json"):
    files["examples/"+name]=project/"examples"/name
for lib in libs:
    files[lib]=project/"target"/lib

archive = out/"swaphall-monitor.tar.gz"
checks = []
with tarfile.open(archive,"w:gz",compresslevel=3) as bundle:
    def put(name, content):
        header = tarfile.TarInfo("swaphall-monitor/"+name)
        header.mode = 0o700 if name.endswith(".sh") else 0o600
        header.size = len(content)
        bundle.addfile(header,io.BytesIO(content))
    for name,path in sorted(files.items()):
        assert path.is_file() and not path.is_symlink()
        raw=path.read_bytes()
        if name=="README.md":
            raw=raw.replace(b"(deploy/",b"(")
        checks.append(hashlib.sha256(raw).hexdigest()+"  "+name+"\n")
        put(name,raw)
    checks.append(hashlib.sha256(build_json).hexdigest()+"  BUILD.json\n")
    put("BUILD.json",build_json)
    put("SHA256SUMS","".join(checks).encode())
digest=hashlib.sha256(archive.read_bytes()).hexdigest()
(archive.parent/(archive.name+".sha256")).write_text(digest+"  "+archive.name+"\n")
print(archive,digest,len(libs),"dependencies")
print("BUILD.json", json.dumps(build, sort_keys=True))

# The reporter also works alongside a running monitor with the same runtime jars.
standalone=out/report.name
if report.resolve()!=standalone.resolve():
    standalone.write_bytes(report.read_bytes())
checksum=hashlib.sha256(standalone.read_bytes()).hexdigest()
(out/(report.name+".sha256")).write_text(checksum+"  "+report.name+"\n")
print(standalone,checksum)

# Upgrade the two JARs without replacing local configuration, systemd settings or journals.
patch=out/"swaphall-stage1.tar.gz"
parts={"swaphall.jar":main.read_bytes(),"swaphall-report.jar":report.read_bytes(),
       "update.py":(project/"deploy/update.py").read_bytes(),
       "UBUNTU.md":(project/"deploy/UBUNTU.md").read_bytes(),
       "RUNTIME.sha256":"".join(line for line in checks if line[66:].startswith("lib/")).encode(),
       "BUILD.json":build_json}
# Snapshot dependencies can change without a version change, so the update carries them.
for lib in libs:
    if "-SNAPSHOT" in lib:
        parts[lib]=(project/"target"/lib).read_bytes()
parts["SHA256SUMS"]="".join(hashlib.sha256(raw).hexdigest()+"  "+name+"\n" for name,raw in parts.items()).encode()
with tarfile.open(patch,"w:gz") as bundle:
    for name,raw in parts.items():
        entry=tarfile.TarInfo("swaphall-stage1/"+name)
        entry.mode=0o600
        entry.size=len(raw)
        bundle.addfile(entry,io.BytesIO(raw))
digest=hashlib.sha256(patch.read_bytes()).hexdigest()
(out/(patch.name+".sha256")).write_text(digest+"  "+patch.name+"\n")
print(patch,digest)
