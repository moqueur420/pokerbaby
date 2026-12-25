"""Exercise the two web scenarios on an isolated loopback server and a fresh browser context."""
import os
from pathlib import Path
import subprocess

ROOT = Path(__file__).resolve().parents[1]
WEB = ROOT / "poker-engine-web/build/install/poker-engine-web/lib"
JAVA = str(Path(os.environ["JAVA_HOME"]) / "bin/java") if "JAVA_HOME" in os.environ else "java"


def main():
    with subprocess.Popen([JAVA, "-Dsun.net.httpserver.disableHostValidation=true", "-cp", str(WEB / "*"),
                           "io.pokerbaby.web.PokerBabyWeb", "0"], cwd=ROOT, stdout=subprocess.PIPE,
                          text=True) as server:
        try:
            address = server.stdout.readline().strip()
            if not address.startswith("PokerBaby: http://localhost:"):
                raise RuntimeError("The test server failed to start")
            port = str(int(address.rsplit(":", 1)[1]))
            for test in ("check_web_tabs.cjs", "check_web_match.cjs"):
                subprocess.run(["node", str(ROOT / "ci" / test), port], timeout=90, cwd=ROOT, check=True)
        finally:
            server.terminate()
            server.wait(timeout=15)


if __name__ == "__main__":
    main()
