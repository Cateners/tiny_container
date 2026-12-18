#!/usr/bin/env python3
# fetch_angle_libs.py -- This file is part of tiny_container.
#
# Tiny Container is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published
# by the Free Software Foundation, either version 3 of the License,
# or any later version.
#
# Downloads Termux's angle-android package and copies its Vulkan-backend
# libraries into app/src/main/jniLibs/arm64-v8a.
#
# Unlike the other prebuilt libraries, these keep their original file names:
# libEGL_angle.so loads libGLESv2_angle.so from its own directory (the APK's
# native library dir), so the files must be found there under these names.
#
# These libraries are needed by the "Mali GPU Acceleration" container option:
# virgl_test_server loads ANGLE instead of the system GLES driver, and ANGLE
# renders through the device's Vulkan driver (Mali's GLES path is broken
# under virgl, its Vulkan driver is not).
#
# The package is located through the Termux apt index and checked against
# the SHA256 listed there, so the script keeps working when Termux updates it.
#
# Usage: python scripts/fetch_angle_libs.py

import hashlib
import io
import os
import sys
import tarfile
import urllib.request

REPO = "https://packages-cf.termux.dev/apt/termux-main"
INDEX = REPO + "/dists/stable/main/binary-aarch64/Packages"
PACKAGE = "angle-android"
VARIANT = "vulkan"
LIBS = [
    "libEGL_angle.so",
    "libGLESv1_CM_angle.so",
    "libGLESv2_angle.so",
    "libfeature_support_angle.so",
]

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
OUT_DIR = os.path.join(ROOT, "app", "src", "main", "jniLibs", "arm64-v8a")


def fetch(url):
    req = urllib.request.Request(url, headers={"User-Agent": "tiny-container-build"})
    with urllib.request.urlopen(req, timeout=120) as resp:
        return resp.read()


def find_package(index_text):
    for block in index_text.split("\n\n"):
        fields = {}
        for line in block.splitlines():
            if ": " in line and not line.startswith(" "):
                key, value = line.split(": ", 1)
                fields[key] = value
        if fields.get("Package") == PACKAGE:
            return fields
    raise SystemExit("%s not found in %s" % (PACKAGE, INDEX))


def ar_members(data):
    if data[:8] != b"!<arch>\n":
        raise SystemExit("not a .deb (ar) archive")
    pos = 8
    while pos + 60 <= len(data):
        header = data[pos:pos + 60]
        name = header[:16].decode().strip().rstrip("/")
        size = int(header[48:58].decode().strip())
        pos += 60
        yield name, data[pos:pos + size]
        pos += size + (size & 1)


def main():
    print("Reading %s" % INDEX)
    pkg = find_package(fetch(INDEX).decode("utf-8"))
    print("Found %s %s" % (PACKAGE, pkg["Version"]))

    deb = fetch(REPO + "/" + pkg["Filename"])
    digest = hashlib.sha256(deb).hexdigest()
    if digest != pkg["SHA256"]:
        raise SystemExit("SHA256 mismatch: got %s, index says %s" % (digest, pkg["SHA256"]))

    data_tar = None
    for name, member in ar_members(deb):
        if name.startswith("data.tar"):
            data_tar = member
    if data_tar is None:
        raise SystemExit("data.tar.* missing from package")

    prefix = "data/data/com.termux/files/usr/opt/angle-android/%s/" % VARIANT
    found = {}
    with tarfile.open(fileobj=io.BytesIO(data_tar), mode="r:*") as tar:
        for info in tar.getmembers():
            path = info.name.lstrip("./")
            if path.startswith(prefix) and info.isfile():
                lib = path[len(prefix):]
                if lib in LIBS:
                    found[lib] = tar.extractfile(info).read()

    missing = [lib for lib in LIBS if lib not in found]
    if missing:
        raise SystemExit("missing from package: %s" % ", ".join(missing))

    os.makedirs(OUT_DIR, exist_ok=True)
    for lib in LIBS:
        target = os.path.join(OUT_DIR, lib)
        with open(target, "wb") as f:
            f.write(found[lib])
        print("  %s (%d bytes)" % (os.path.relpath(target, ROOT), len(found[lib])))
    print("Done.")


if __name__ == "__main__":
    sys.exit(main())
