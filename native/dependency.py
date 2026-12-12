"""Resolve the exact kernel and upstream tree for the Android source set."""
from pathlib import Path
import subprocess, sys, os, shutil, tempfile

control = "b15c7809e876ffa62273e59327c7d85066989dcc"
runtime = "0fdb60ae13975f1c1f4b2d9d5e711a82123082fe"
out = Path(sys.argv[1]).resolve()
out.parent.mkdir(parents=True, exist_ok=True)
with tempfile.TemporaryDirectory(dir=out.parent) as tmp:
    root = Path(tmp) / "kernel"
    def git(*args):
        return subprocess.check_output(["git", "-C", str(root), *args], text=True).strip()
    root.mkdir()
    git("init", "-q")
    for repo, rev, local in [("Asterion-Comander", control, "CONTROL_SOURCE"), (".asterion", runtime, "WP09_SOURCE")]:
        git("fetch", "--no-tags", "--depth=1", os.environ.get(local, f"https://github.com/Azrazieliz/{repo}.git"), rev)
        if git("rev-parse","FETCH_HEAD") != rev:
            raise RuntimeError("Dependency identity mismatch")
    git("sparse-checkout","init","--cone")
    git("sparse-checkout","set","scripts","native/control-intelligence","shared/asterion-files","docs/control-native-intelligence")
    git("checkout","--detach",control)
    delivery = Path(tmp) / "delivery"
    subprocess.run([sys.executable, str(root/"scripts/build_control_native.py"), str(delivery)], cwd=root, check=True)
    if out.exists():
        shutil.rmtree(out)
    delivery.rename(out)
