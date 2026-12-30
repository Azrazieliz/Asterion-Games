"""Build the same pinned CPU-only JNI library for developer integration tests.
The result is outside Android source sets and is never added to an APK.
"""
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile

CONTROL = "b15c7809e876ffa62273e59327c7d85066989dcc"
WP09 = "0fdb60ae13975f1c1f4b2d9d5e711a82123082fe"
OUT = Path(__file__).resolve().parents[1] / "app/build/host-jni"


def main():
    OUT.mkdir(parents=True, exist_ok=True)
    env = os.environ.copy()
    target = Path(env.get("CARGO_TARGET_DIR", OUT / "target")).resolve()
    env["CARGO_TARGET_DIR"] = str(target)
    with tempfile.TemporaryDirectory(dir=OUT) as directory:
        root = Path(directory)

        def run(*command):
            subprocess.run(command, cwd=root, env=env, check=True)

        run("git", "init", "-q")
        for repo, rev, local in [("Asterion-Comander", CONTROL, "CONTROL_SOURCE"),
                                 (".asterion", WP09, "WP09_SOURCE")]:
            run("git", "fetch", "--no-tags", "--depth=1",
                env.get(local, f"https://github.com/Azrazieliz/{repo}.git"), rev)
            if subprocess.check_output(["git", "rev-parse", "FETCH_HEAD"], cwd=root, text=True).strip() != rev:
                raise RuntimeError("Host dependency identity mismatch")
        run("git", "sparse-checkout", "init", "--cone")
        run("git", "sparse-checkout", "set", "scripts", "shared/asterion-files", "native/control-intelligence", "docs/control-native-intelligence")
        run("git", "checkout", "--detach", CONTROL)
        run(sys.executable, "scripts/verify_control_wp09.py")
        run("cargo", "build", "--locked", "--lib", "--manifest-path", "native/control-intelligence/Cargo.toml")
        run("git", "diff", "--exit-code", "HEAD")
        lib = "libcontrol_intelligence.so"
        shutil.copyfile(target / "debug" / lib, OUT / (lib + ".new"))
        (OUT / (lib + ".new")).replace(OUT / lib)
        print(OUT / lib)


if __name__ == "__main__":
    main()
