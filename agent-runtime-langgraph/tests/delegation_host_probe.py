"""Run the remote acceptance command against the isolated Spring test host."""

import os
import runpy
import tempfile
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from time import sleep
from urllib.parse import urlsplit

from workflow_agent_runtime.http_dispatch import HttpDispatchClient
from workflow_agent_runtime.isolated import IsolatedGraphWorker
from workflow_agent_runtime.postgres import initialize_checkpoint_store


def main():
    url = os.environ["DELEGATION_URL"]
    assert urlsplit(url).hostname == "127.0.0.1"
    config = {
        "bindResults": True,
        "baseUrl": url,
        "providerId": int(os.environ["DELEGATION_PROVIDER"]),
        "username": "http-admin",
        "passwordEnv": "DELEGATION_PASSWORD",
        "model": "mock",
        "artifactDigest": "b" * 64,
    }
    dsn = os.environ["DELEGATION_DSN"]
    initialize_checkpoint_store(dsn)
    installer = runpy.run_path("../scripts/demo/check-delegation.py")["run"]
    worker = IsolatedGraphWorker(
        slots=1,
        dispatch=HttpDispatchClient(
            url,
            worker_token="x" * 40,
            worker_id="offline-host-probe",
            artifact_digest=config["artifactDigest"],
            allow_loopback_http=True,
        ),
        endpoint=url,
        checkpoint_dsn=dsn,
        allow_loopback_http=True,
        stall_seconds=30,
        artifact_digest=config["artifactDigest"],
    )

    try:
        with tempfile.TemporaryDirectory() as directory, ThreadPoolExecutor(1) as jobs:
            state = Path(directory) / "state.json"
            assert installer(config, state)["status"] == "PUBLISHED"
            job = jobs.submit(installer, config, state, True, 75)
            while not job.done():
                for outcome in worker.poll():
                    print(outcome, flush=True)
                sleep(0.2)
            result = job.result()
            assert result["status"] == "PASSED"
            assert installer(config, state, True, 5) == result
    finally:
        worker.close()


if __name__ == "__main__":
    main()
