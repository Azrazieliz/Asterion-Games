"""Verify the assembled offline CPU/Vulkan Android payload, including every shipped IR."""
import argparse
import hashlib
import json
from pathlib import Path
import zipfile


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def verify(apk: Path):
    with zipfile.ZipFile(apk) as payload:
        names = payload.namelist()
        require(len(names) == len(set(names)), "Duplicate paths in archive")
        abis = {name.split("/")[1] for name in names if name.startswith("lib/") and name.endswith(".so")}
        require(abis == {"arm64-v8a"}, f"Unsupported native targets: {abis}")
        receipt = json.loads(payload.read("assets/asterion/games-vulkan.json"))
        require(receipt["backend"] == "cpu-vulkan" and receipt["foundation"]["ok"] is True,
                "Invalid Vulkan build receipt")
        require(receipt["control"] == "b15c7809e876ffa62273e59327c7d85066989dcc" and
                receipt["foundation"]["upstreamRevision"] == "0fdb60ae13975f1c1f4b2d9d5e711a82123082fe",
                "Unrecognized native dependency revision")
        require({"libasterion_accel.so", "libcontrol_intelligence.so"} == set(receipt["libraries"]),
                "Incomplete kernel receipt")
        require("lib/arm64-v8a/libmlkit_google_ocr_pipeline.so" in names, "Missing local OCR")
        for library, expected in receipt["libraries"].items():
            digest = hashlib.sha256()
            with payload.open("lib/arm64-v8a/" + library) as binary:
                for block in iter(lambda: binary.read(1 << 20), b""):
                    digest.update(block)
            require(digest.hexdigest() == expected, "Changed library: " + library)
        world = json.loads(payload.read("assets/noworld/collection.json"))
        require(world["revision"] == "9382b175075ae60ce763440fffb19588c7ab3d54", "Wrong NoWorld source")
        exports = {item["ir_sha256"] for entry in world["sources"] for item in entry["exports"]}
        require(exports, "No operational definitions")
        for key in exports:
            require(hashlib.sha256(payload.read("assets/noworld/" + key)).hexdigest() == key,
                    "Damaged NoWorld definition: " + key)
        print(f"Verified ARM64 Control, acceleration, OCR and {len(exports)} NoWorld definitions")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    verify(parser.parse_args().apk)
