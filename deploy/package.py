"""Package only the declared runtime classpath, public samples and the Ubuntu user service."""
import hashlib
import io
from pathlib import Path
import re
import sys
import tarfile
import zipfile

project = Path(__file__).resolve().parents[1]
out = Path(sys.argv[1]) if len(sys.argv)>1 else project / "target"
out.mkdir(parents=True, exist_ok=True)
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
files = {"swaphall.jar":main, "swaphall-report.jar":report, "README.md":project/"README.md"}
for name in ("install-user.sh","swaphall-monitor.service","UBUNTU.md"):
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
            raw=raw.replace(b"(deploy/UBUNTU.md)",b"(UBUNTU.md)")
        checks.append(hashlib.sha256(raw).hexdigest()+"  "+name+"\n")
        put(name,raw)
    put("SHA256SUMS","".join(checks).encode())
digest=hashlib.sha256(archive.read_bytes()).hexdigest()
(archive.parent/(archive.name+".sha256")).write_text(digest+"  "+archive.name+"\n")
print(archive,digest,len(libs),"dependencies")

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
       "RUNTIME.sha256":"".join(line for line in checks if line[66:].startswith("lib/")).encode()}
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
