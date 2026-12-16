#!/usr/bin/env python3
"""Run offline Android and Compose tests on an isolated Android CLI apksim instance."""
import argparse
import os
from pathlib import Path
import re
import shutil
import signal
import socket
import subprocess
import tempfile
import time
import uuid

ROOT = Path(__file__).resolve().parents[1]
PACKAGE = "ru.vlad.triliumnotes"
SMOKE = ["ui.NoteRowTest", "ui.LibraryScreenTest"]
SUITE = SMOKE + [
    "AppLanguageTest",
    "capture.QuickNoteRequestTest",
    "data.AttachmentManagerTest",
    "data.AttachmentPlaceholderTest",
    "data.AttachmentReadConcurrencyTest",
    "data.AttachmentUploadTest",
    "data.CreateFolderRepositoryTest",
    "data.DataLocalizationTest",
    "data.DeleteNotesRepositoryTest",
    "data.HiddenNotesRepositoryTest",
    "data.LibraryPreferencesTest",
    "data.LoadFailureMessageTest",
    "data.NoteHistoryTest",
    "data.NoteResourcesTest",
    "data.OfflineSyncTest",
    "data.PublicationRepositoryRegressionTest",
    "data.SessionStoreTest",
    "data.TreeOperationsRepositoryTest",
    "data.TriliumApiBranchIdsTest",
    "data.TriliumApiChallengeTest",
    "data.TriliumApiCoverageTest",
    "data.TriliumApiStreamingTest",
    "data.TriliumAuthTest",
    "diagrams.DiagramPackagesTest",
    "diagrams.DiagramResourcePolicyTest",
]


def run(*args, timeout=60, **kwargs):
    return subprocess.run(args, cwd=ROOT, timeout=timeout, text=True, **kwargs)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--no-build", action="store_true", help="use existing debug APKs")
    selection = parser.add_mutually_exclusive_group()
    selection.add_argument("--smoke", action="store_true", help="run just the Compose navigation tests")
    selection.add_argument("--class", dest="classes", action="append", help="relative class or class#method")
    args = parser.parse_args()
    cli = shutil.which("android")
    adb = shutil.which("adb")
    if not cli or not adb:
        parser.error("add Android CLI and Android SDK platform-tools to PATH")
    classes = args.classes or (SMOKE if args.smoke else SUITE)
    minimum = len(classes) if args.classes else (22 if args.smoke else 244)
    tests = ",".join(PACKAGE + "." + name for name in classes)
    if not re.fullmatch(r"[a-zA-Z0-9_.,#]+", tests):
        parser.error("invalid test name")
    if not args.no_build:
        run("./gradlew", "-PdemoBuild=true", ":app:assembleDebug", ":app:assembleDebugAndroidTest",
            timeout=900, check=True)
    env = dict(os.environ, ANDROID_CLI_APKSIM="1", ADB_MDNS="0", ADB_MDNS_OPENSCREEN="0")
    prefix = [cli, "--no-metrics", "apksim", "--"]
    run(*prefix, "version", env=env, timeout=600, check=True)
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = str(sock.getsockname()[1])
    serial = "127.0.0.1:" + port
    instance = "trilium-" + uuid.uuid4().hex
    target = [adb, "-s", serial]
    with tempfile.TemporaryFile(mode="w+") as log:
        proc = subprocess.Popen([*prefix, "adbd", "--port", port, "--instance", instance,
                                 "--headless", "--no-register"], env=env, start_new_session=True,
                                stdout=log, stderr=subprocess.STDOUT)
        try:
            for _ in range(60):
                if proc.poll() is not None:
                    log.seek(0)
                    raise SystemExit(log.read()[-2000:] or "droidsim exited")
                time.sleep(0.25)
                run(adb, "connect", serial, capture_output=True, timeout=8)
                prop = run(*target, "shell", "getprop", "ro.droidsim", capture_output=True, timeout=8)
                if prop.stdout.strip() == "1" and proc.poll() is None:
                    break
            else:
                raise SystemExit("droidsim did not become ready")
            for apk in ["debug/app-debug.apk", "androidTest/debug/app-debug-androidTest.apk"]:
                run(*target, "install", "-r", "app/build/outputs/apk/" + apk, timeout=120, check=True)
            result = run(*target, "shell", "am", "instrument", "-w", "-e", "class", tests,
                         PACKAGE + ".test/androidx.test.runner.AndroidJUnitRunner",
                         timeout=480, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
            print(result.stdout)
            passed = re.search(r"^OK \(([1-9]\d*) tests?\)\s*$", result.stdout, re.M)
            if result.returncode or not passed or int(passed[1]) < minimum:
                raise SystemExit("droidsim suite failed or did not run in full")
        finally:
            try:
                run(adb, "disconnect", serial, capture_output=True, timeout=10)
            finally:
                for sig in (signal.SIGTERM, signal.SIGKILL):
                    try:
                        os.killpg(proc.pid, sig)
                        proc.wait(timeout=5)
                        break
                    except ProcessLookupError:
                        break
                    except subprocess.TimeoutExpired:
                        continue
                shutil.rmtree(Path.home() / ".apksim" / "run" / instance, ignore_errors=True)


if __name__ == "__main__":
    main()
