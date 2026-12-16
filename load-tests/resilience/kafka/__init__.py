"""Admin observations and controlled failure of one broker inside the disposable lab."""

import os
from pathlib import Path
import subprocess
import tempfile
import time
import zipfile


def _install(dc):
    """Use the actual application client and the host JDK. No downloading an extra Kafka distribution."""
    jar = Path(os.environ["RESILIENCE_JAR"]).resolve(strict=True)
    javac = str(Path(os.environ["JAVA_HOME"], "bin/javac")) if "JAVA_HOME" in os.environ else "javac"
    with tempfile.TemporaryDirectory() as tmp, zipfile.ZipFile(jar) as app:
        for dependency in ("kafka-clients", "slf4j-api"):
            names = [n for n in app.namelist() if n.startswith(f"BOOT-INF/lib/{dependency}-") and n.endswith(".jar")]
            if len(names) != 1:
                raise RuntimeError(f"Expected one {dependency} library inside {jar}")
            Path(tmp, f"{dependency}.jar").write_bytes(app.read(names[0]))
        subprocess.run([javac, "--release", "21", "-cp", f"{tmp}/*", "-d", tmp,
                        str(Path(__file__).with_name("KafkaProbe.java"))], check=True, timeout=30)
        dc("cp", tmp + "/.", "kafka-probe:/tmp", timeout=30)


def _probe(dc, *args):
    output = dc("exec", "-T", "kafka-probe", "java", "-Xmx96m", "-cp", "/tmp/*:/tmp",
                "KafkaProbe", *args, timeout=60)
    return {key: int(value) for key, value in
            (pair.split("=", 1) for pair in output.strip().splitlines()[-1].split())}


def _wait(dc, *args, timeout):
    deadline = time.monotonic() + timeout
    while True:
        try:
            status = _probe(dc, *args)
            if not status.get("pending"):
                return status
        except (subprocess.CalledProcessError, subprocess.TimeoutExpired) as exc:
            status = exc.stderr or str(exc)
        if time.monotonic() >= deadline:
            raise RuntimeError(f"Kafka probe {args} did not converge: {status}")
        time.sleep(1)


def wait_ready(dc, timeout=90):
    """Call after starting kafka1, kafka2, kafka3 and kafka-probe, before starting the app."""
    _install(dc)
    return _wait(dc, "ready", timeout=timeout)


def group_snapshot(dc, group="onlineorder-merchant", topic="order-events"):
    """Lag is computed per partition against committed offsets, even with no active consumer."""
    sample = _probe(dc, "group", group, topic)
    positions = []
    for partition in range(sample["partitions"]):
        commit = sample.pop(f"committed_{partition}")
        positions.append(dict(partition=partition, owner=sample.pop(f"owner_{partition}"),
                              committed=commit if commit >= 0 else None, end=sample.pop(f"end_{partition}")))
    return dict(group=group, topic=topic, positions=positions, **sample)


def drill(dc, during_failure=None):
    """Requires the app's order-events topic. Use once per fresh project, after wait_ready."""
    setup = _probe(dc, "prepare")
    before = _wait(dc, "topology", "3", timeout=90)
    if before["leader"] != setup["leader"] or before["leader"] not in (1, 2, 3):
        raise RuntimeError(f"Unstable order-events partition 0 leader: {before}")
    _probe(dc, "baseline")
    service = f"kafka{before['leader']}"
    started = time.monotonic()
    try:
        dc("kill", "-s", "SIGKILL", service, timeout=20)
        during = _wait(dc, "topology", "2", timeout=90)
        election_s = time.monotonic() - started
        if during["leader"] == before["leader"]:
            raise RuntimeError("Expected a different leader for order-events partition 0")
        degraded = _probe(dc, "degraded")
        result = during_failure() if during_failure else None
    finally:
        restart = time.monotonic()
        dc("start", service, timeout=30)
        after = _wait(dc, "topology", "3", timeout=90)
        recovery_s = time.monotonic() - restart
    verified = _probe(dc, "verify")
    return {"before": before, "during": during, "after": after, "partitions": setup["partitions"],
            "min_isr_2_accepted": degraded["accepted"], "min_isr_3_rejected": degraded["rejected"],
            "verified_records": verified["verified"], "leader_change_observed_s": round(election_s, 3),
            "isr_restored_observed_s": round(recovery_s, 3), "during_failure": result}


def with_required_isr(dc, callback):
    """While one node is down in drill(), temporarily require three in-sync order replicas."""
    def require(action, expected):
        state = _probe(dc, action)
        if state.get("min_isr") != expected:
            raise RuntimeError(f"Unexpected order-events minISR after {action}: {state}")

    require("require-isr", 2)
    try:
        require("block", 3)
        return callback()
    finally:
        # Even an interrupted/timed-out config request may have reached the controller.
        require("release", 2)
