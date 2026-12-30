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
    profile = os.environ.get("GAMES_NATIVE_PROFILE", "qairt")
    if profile == "vulkan":
        import vulkan
        vulkan.build(root, delivery)
    elif profile == "qairt":
        subprocess.run([sys.executable, str(root/"scripts/build_control_native.py"), str(delivery)], cwd=root, check=True)
    else:
        raise ValueError(f"Unknown Games native profile: {profile}")
    if out.exists():
        shutil.rmtree(out)
    delivery.rename(out)

# Ship only NoWorld's declarative operational sources, never Unreal binaries or save data.
import hashlib, json
world = "9382b175075ae60ce763440fffb19588c7ab3d54"
with tempfile.TemporaryDirectory(dir=out.parent) as tmp:
    root = Path(tmp)
    git("init","-q")
    git("fetch","--depth=1","--no-tags",os.environ.get("NOWORLD_SOURCE",
        "https://github.com/Azrazieliz/NoWorld-False-Horizon.git"),world)
    def blob(path):
        return subprocess.check_output(["git","-C",str(root),"show",world+":"+path])
    prefix="Content/Asterion/NoWorld/OperationalSources/"
    collection=json.loads(blob(prefix+"collection.json"))
    target=out/"assets/noworld"
    target.mkdir(parents=True)
    collection["revision"]=world
    for source in collection["sources"]:
        for export in source["exports"]:
            path=export["ir"]
            if not path.startswith(prefix) or ".." in path:
                raise ValueError("Invalid source location")
            program=blob(path)
            if hashlib.sha256(program).hexdigest()!=export["ir_sha256"]:
                raise ValueError("Changed NoWorld operational source: "+path)
            (target/export["ir_sha256"]).write_bytes(program)
    (target/"collection.json").write_text(json.dumps(collection))
