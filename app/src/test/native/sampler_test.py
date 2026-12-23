"""Linux host smoke test, no phone or privileged files required."""
import pathlib
import subprocess
import tempfile
import time

source = pathlib.Path(__file__).resolve().parents[2] / "main/cpp/sampler.cpp"
with tempfile.TemporaryDirectory() as directory:
    work = pathlib.Path(directory)
    # Compile the production loop against synthetic power nodes and a fake dumpsys.
    code = source.read_text().replace("/sys/class/power_supply/", "./")
    code = code.replace("/system/bin/dumpsys", "./dump")
    (work / "test.cpp").write_text(code)
    subprocess.run(["g++", "-std=c++17", "-Wall", "-Werror", "test.cpp", "-o", "test"],
                   cwd=work, check=True)
    (work / "battery").mkdir()
    for key, value in dict(status="Discharging", capacity=72, current_now=-300000,
                           voltage_now=4000000, charge_full=5100000, temp=325,
                           charge_counter=3500000).items():
        (work / "battery" / key).write_text(str(value) + "\n")
    dump = work / "dump"
    dump.write_text("""#!/bin/sh
echo "$*" >> queries
echo mWakefulness=Awake
echo 'topResumedActivity=ActivityRecord{abcd u0 dev.sample/.Home t123}'
""")
    dump.chmod(0o700)
    cmd = ["./test", "--run", "samples", "pid", "state"]
    proc = subprocess.Popen(cmd, cwd=work)
    try:
        for _ in range(100):
            if (work / "state").exists():
                break
            time.sleep(.03)
        state = (work / "state").read_text().strip().split("|")
        assert state[0] == str(proc.pid) and state[2:] == ["1", "3", "5100000", "5"]
        assert subprocess.run(cmd, cwd=work, timeout=2).returncode == 3
        time.sleep(3.2)
        lines = (work / "samples").read_text().splitlines()
        assert len(lines) == 2
        assert all(line.endswith("|1|72|4000000|-300000|325|3|3500000|dev.sample") for line in lines)
        assert len((work / "queries").read_text().splitlines()) == 2
        (work / "battery/status").write_text("Charging\n")
        time.sleep(3)
        assert (work / "state").read_text().strip().split("|")[3] == "15"
        assert "|325|2|" in (work / "samples").read_text().splitlines()[-1]
    finally:
        proc.terminate()
        proc.wait(timeout=3)
