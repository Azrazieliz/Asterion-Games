"""Build the pinned Control kernel with WP09 CPU and Vulkan backends on Linux.
QAIRT stays exclusive to the upstream licensed build. No vendor binaries are used.
"""
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys


def build(root, delivery):
    sys.path.insert(0, str(root / "scripts"))
    from control_native_delivery import inspect_elf, sha, source_inventory, PUBLIC
    from verify_control_wp09 import verify

    foundation, sources = verify(), source_inventory()
    ndk = Path(os.environ["ANDROID_NDK_HOME"])
    tools = ndk / "toolchains/llvm/prebuilt/linux-x86_64/bin"
    glslang = os.environ.get("ASTERION_GLSLANG", "glslang")
    driver = root / "shared/asterion-files/native/acceleration"
    stage = delivery.parent / "shaders"
    stage.mkdir()
    libs = delivery / "jniLibs/arm64-v8a"
    libs.mkdir(parents=True)
    env = os.environ.copy()
    triple = "aarch64-linux-android"
    cc = tools / (triple + "29-clang")
    cxx = tools / (triple + "29-clang++")
    env.update(CC_aarch64_linux_android=str(cc), CXX_aarch64_linux_android=str(cxx),
               AR_aarch64_linux_android=str(tools / "llvm-ar"),
               CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER=str(cc),
               ASTERION_CONTROL_ACCEL_LIB_DIR=str(libs),
               RUSTFLAGS=env.get("RUSTFLAGS", "") + " -C link-arg=-Wl,-z,max-page-size=16384")
    # WP09 also links an Android cdylib before Control's build.rs runs.
    # Give both crates the search directory, including paths containing spaces.
    flags = env.get("CARGO_ENCODED_RUSTFLAGS")
    if flags is None:
        flags = "\x1f".join(env["RUSTFLAGS"].split())
    else:
        flags += "\x1f-C\x1flink-arg=-Wl,-z,max-page-size=16384"
    env["CARGO_ENCODED_RUSTFLAGS"] = flags + "\x1f-L\x1fnative=" + str(libs)
    env.setdefault("CARGO_TARGET_DIR", str(delivery.parent / "target"))

    def run(*cmd):
        subprocess.run(cmd, check=True, cwd=root, env=env)

    shaders = []
    for mode in (None, "MODE=0", "MODE=1", "MODE=2", "PADDED=1"):
        path = stage / f"kernel{len(shaders)}.spv"
        run(glslang, "-V", "--target-env", "vulkan1.2" if mode else "vulkan1.1",
            "-Os", *(["-D" + mode] if mode else []),
            driver / "shaders" / ("cooperative.comp" if mode else "tensor.comp"), "-o", path)
        shaders.append(path)

    # Bind this profile independently from the upstream NPU driver qualifications.
    headers = tools.parent / "sysroot/usr/include"
    identity = hashlib.sha256(b"games-vulkan-v1\0" + Path(__file__).read_bytes())
    for directory in ("vulkan", "vk_video"):
        for header in sorted((headers / directory).rglob("*.h")):
            identity.update(str(header.relative_to(headers)).encode() + b"\0")
            identity.update(bytes.fromhex(sha(header)))
    env["ASTERION_VULKAN_HEADER_DIGEST"] = identity.hexdigest()
    run(sys.executable, driver / "embed_spirv.py", shaders[0], stage / "tensor_spv.h", *shaders[1:])

    # Generate a Vulkan-only translation unit. Keep upstream sources byte-identical.
    # Reject HTP at dispatch and cache admission before acquiring any resources.
    cpp = (driver / "driver.cpp").read_text()
    start = cpp.index("        else if(r.backend==AST_BACKEND_QNN_HTP)")
    cpp = cpp[:start] + cpp[cpp.index("        else throw ast::Failure", start):]
    cpp = cpp.replace("if(r.backend!=AST_BACKEND_VULKAN&&",
        'if(r.backend==AST_BACKEND_QNN_HTP)throw ast::Failure(AST_UNSUPPORTED,"Vulkan build excludes QAIRT");\n        if(r.backend!=AST_BACKEND_VULKAN&&')
    cpp = "\n".join(line for line in cpp.splitlines() if "ast::qnn_trim();" not in line)
    for operation in ("read(bytes,capacity,written)", "write(bytes,length)"):
        cpp = cpp.replace("return ast::qnn_cache_" + operation, "return AST_UNSUPPORTED")
    if "ast::qnn_cache_" in cpp or "ast::qnn_dispatch(" in cpp:
        raise RuntimeError("Unrecognized driver dispatch layout")
    (stage / "vulkan.cpp").write_text(cpp)
    run(cxx, "-std=c++17", "-O3", "-fPIC", "-shared", "-static-libstdc++",
        "-Wl,-soname,libasterion_accel.so", "-Wl,-z,max-page-size=16384", "-Wl,--no-undefined",
        "-I", driver, stage / "vulkan.cpp", "-lvulkan", "-ldl", "-llog",
        "-o", libs / "libasterion_accel.so")
    run("cargo", "build", "--locked", "--release", "--lib", "--target", triple,
        "--manifest-path", root / "native/control-intelligence/Cargo.toml")
    library = Path(env["CARGO_TARGET_DIR"]) / triple / "release/libcontrol_intelligence.so"
    shutil.copyfile(library, libs / library.name)
    for lib in libs.glob("*.so"):
        run(tools / "llvm-strip", "--strip-unneeded", lib)
        dependencies = set(inspect_elf(lib, "arm64-v8a", tools / "llvm-readelf"))
        if dependencies - PUBLIC - {"libasterion_accel.so"}:
            raise RuntimeError(f"Unresolved dependency in {lib.name}: {dependencies}")
    if verify() != foundation or source_inventory() != sources:
        raise RuntimeError("Native sources changed during build")
    assets = delivery / "assets/asterion"
    assets.mkdir(parents=True)
    (assets / "games-vulkan.json").write_text(json.dumps({
        "backend": "cpu-vulkan", "deviceQualified": False, "generalIntelligenceQualified": False,
        "foundation": foundation, "driver": (stage / "driver_fingerprint.txt").read_text(),
        "control": subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=root, text=True).strip(),
        "libraries": {lib.name: sha(lib) for lib in sorted(libs.glob("*.so"))},
    }, indent=2))
