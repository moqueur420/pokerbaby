"""Child-only failure injection for test_recovery.py. Never targets an existing process."""

import os
from pathlib import Path
import subprocess
import sys
import time
from unittest.mock import patch

from pokerbaby_train import checkpoints, experiment, runtime, series, update
from pokerbaby_train.plan import read_json


def stop_collection(*args):
    def intercept(command, **kwargs):
        # Stop exactly the Java collector just launched by the Python trainer.
        folder = path / "series/i0000-00"
        with subprocess.Popen(command) as child:
            try:
                deadline = time.monotonic() + 60
                while child.poll() is None and time.monotonic() < deadline:
                    try:
                        point = read_json(folder / "checkpoint.json")
                    except (FileNotFoundError, PermissionError):
                        point = None
                    if point and point["nextBlock"] > 0:
                        child.kill()
                        child.wait(timeout=30)
                        os._exit(71)
                    time.sleep(0.001)
                raise AssertionError("Did not reach a live series checkpoint")
            finally:
                if child.poll() is None:
                    child.kill()

    with patch.object(subprocess, "run", intercept):
        runtime.java(*args)


def stop_gradient(*args):
    original_step(*args)
    os._exit(72)


def stop_publication(archive, *args):
    original_publish(archive, *args)
    if archive.generation == 1:
        os._exit(73)


if __name__ == "__main__":
    path, source = map(Path, sys.argv[2:])
    if sys.argv[1] == "collection":
        series.java = stop_collection
        experiment.execute("train", path, source)
    elif sys.argv[1] == "gradient":
        original_step = update._step
        update._step = stop_gradient
        experiment.execute("resume", path)
    elif sys.argv[1] == "publication":
        original_publish = checkpoints.Archive.publish
        checkpoints.Archive.publish = stop_publication
        experiment.execute("resume", path)
    raise AssertionError("Interruption point was not reached")
