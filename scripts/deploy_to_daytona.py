"""Host the FareSplit web app inside a Daytona sandbox and print a public link.

Before running:
    ./mvnw -q -DskipTests package          (builds target/faresplit-0.1.0.jar)
    pip install "daytona[v0-sdk]>=2,<3"    (needs Python 3.10 or newer)

Run from the project folder:
    python scripts/deploy_to_daytona.py

It reads your keys from .env and passes them into the sandbox, so only use a sandbox on your own account.
The sandbox is created on the same Daytona platform the app's desks use (the SDK's "v0" interface, which
is what a dtn_ key from app.daytona.io works with). It does not stop on its own, so delete it in the
Daytona dashboard when you are done.
"""
import os
import sys
import time

JAR = "target/faresplit-0.1.0.jar"
KEYS = ("DAYTONA_API_KEY", "LLM_BASE_URL", "LLM_API_KEY", "LLM_MODEL", "SERPAPI_KEY",
        "NOSANA_BASE_URL", "NOSANA_API_KEY", "NOSANA_MODEL",
        "VISION_BASE_URL", "VISION_API_KEY", "VISION_MODEL",
        "FARESPLIT_FETCH", "FARESPLIT_SEARCH_CACHE_TTL")


def read_env(path=".env"):
    values = {}
    if not os.path.exists(path):
        sys.exit("No .env here. Run this from the project folder, after copying .env.example to .env.")
    for line in open(path, encoding="utf-8"):
        line = line.strip()
        if line and not line.startswith("#") and "=" in line:
            key, value = line.split("=", 1)
            values[key.strip()] = value.strip()
    return values


def run(sandbox, command, timeout=120):
    r = sandbox.process.exec(command, timeout=timeout)
    return r.exit_code, (r.result or "")


def main():
    if not os.path.exists(JAR):
        sys.exit(f"{JAR} not found. Build it first: ./mvnw -q -DskipTests package")
    env = read_env()
    if not env.get("DAYTONA_API_KEY"):
        sys.exit("DAYTONA_API_KEY is blank in .env")

    from daytona import Daytona, DaytonaConfig
    from daytona.v0 import CreateSandboxFromSnapshotParams

    daytona = Daytona(DaytonaConfig(api_key=env["DAYTONA_API_KEY"])).v0
    app_env = {k: env[k] for k in KEYS if env.get(k)}
    app_env["FARESPLIT_EXECUTOR"] = "daytona"  # desks still get one sandbox each

    sandbox = daytona.create(CreateSandboxFromSnapshotParams(env_vars=app_env, labels={"app": "faresplit-web"},
                                                             auto_stop_interval=0), timeout=180)
    print("Sandbox:", sandbox.id)

    print("Checking for Java ...")
    if run(sandbox, "java -version")[0] != 0:
        print("Installing Java 21 (a minute or two) ...")
        code, out = run(sandbox, "sudo apt-get update -qq && sudo apt-get install -y -qq openjdk-21-jre-headless",
                        timeout=600)
        if code != 0:
            sys.exit("Could not install Java:\n" + out[-1600:])

    home = run(sandbox, "echo $HOME")[1].strip() or "/home/daytona"
    print("Uploading the app (about a minute) ...")
    sandbox.fs.upload_file(JAR, f"{home}/faresplit.jar")

    print("Starting the app ...")
    run(sandbox, f"cd {home} && (setsid nohup java -jar faresplit.jar > app.log 2>&1 &)")
    for _ in range(40):
        time.sleep(3)
        if "Started FareSplitApplication" in run(sandbox, f"tail -5 {home}/app.log")[1]:
            break
    else:
        print("The app did not report that it started. Last lines of its log:")
        print(run(sandbox, f"tail -20 {home}/app.log")[1])
        sys.exit(1)

    link = sandbox.create_signed_preview_url(8080, expires_in_seconds=6 * 3600)
    print("\nOpen this link (valid for 6 hours):\n" + link.url)
    print("\nWhen you are done, delete sandbox", sandbox.id, "in the Daytona dashboard.")


if __name__ == "__main__":
    main()
