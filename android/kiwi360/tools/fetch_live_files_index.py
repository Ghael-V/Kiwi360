#!/usr/bin/env python3
# SPDX-FileCopyrightText: Copyright 2026 Kiwi360 Project
# SPDX-License-Identifier: LicenseRef-PolyForm-Shield-1.0.0
"""Writes the index of the files games kept on Xbox Live, which the core embeds.

Does that part of `xb fetchdata` alone: gets the logs of the public archive, not
the files, and writes build/data_repos/xstorage/xstorage.json. Run it from
anywhere before configuring the core with CMake, and again to update the index.
Without it the core builds, but games can't download those files.
"""

import importlib.util
import os
import shutil
import stat
import subprocess
import sys
import tempfile

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), *[".."] * 3))
ARCHIVE = "AdrianCassar/TitleManagedStorageArchiveXbox360"


def remove_readonly(func, path, _):
    """git marks its objects read-only, which stops Windows deleting them."""
    os.chmod(path, stat.S_IWRITE)
    func(path)


def main():
    # Its file name has a dash, so a plain import can't name it.
    spec = importlib.util.spec_from_file_location(
        "xenia_build", os.path.join(ROOT, "xenia-build.py"))
    xenia_build = importlib.util.module_from_spec(spec)
    sys.dont_write_bytecode = True
    spec.loader.exec_module(xenia_build)

    index = os.path.join(ROOT, "build", "data_repos", "xstorage",
                         "xstorage.json")
    clone = os.path.join(tempfile.mkdtemp(), "archive")
    git = ["git", "-C", clone]
    try:
        subprocess.check_call([
            "git", "clone", "--quiet", "--depth=1", "--filter=blob:none",
            "--no-checkout", f"https://github.com/{ARCHIVE}.git", clone])
        subprocess.check_call(git + ["sparse-checkout", "set", "--no-cone",
                                     "/$Logs/"])
        subprocess.check_call(git + ["checkout", "--quiet"])
        xenia_build.write_xstorage_index(
            clone, f"https://raw.githubusercontent.com/{ARCHIVE}", index)
    finally:
        shutil.rmtree(os.path.dirname(clone), onerror=remove_readonly)
    print(f"{index}: {os.path.getsize(index)} bytes")


if __name__ == "__main__":
    main()
