#!/usr/bin/env python3
"""Export narrow launch diagnostics; no account names, credentials, or content."""
import argparse
import json
import re
import subprocess
from datetime import datetime, timezone

MARKER = re.compile(
    r"\bMC_(?:PROCESS_(?:NO_SLOT|SLOT_IN_USE|RESTART_CONFLICT|INIT_FAILED|READY|DIED)"
    r"|PROVIDER_(?:LOOKUP_FAILED|NO_REPLY|NO_CLIENT|NO_PID)|ATTACH_FAILED"
    r"|ACTIVITY_(?:START_FAILED|RESUMED)|LAUNCH_(?:NO_ACTIVITY|REJECTED|REQUESTED|ACCEPTED|FAILED|UNCONFIRMED))"
    r"(?:\s+profile=\d+)?(?:\s+slot=\d+)?"
    r"(?:\s+authority=[a-zA-Z0-9_.]+)?(?:\s+resolvesToHost=(?:true|false))?"
    r"(?:\s+package=[a-zA-Z0-9_.]+)?"
)
def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", help="ADB device serial (not written to report)")
    parser.add_argument("--output", default="maxcloner-launch-evidence.json")
    args = parser.parse_args()
    adb = ["adb"] + (["-s", args.serial] if args.serial else [])
    def cmd(*parts):
        return subprocess.check_output(adb + list(parts), text=True, timeout=30).strip()
    try:
        model = cmd("shell", "getprop", "ro.product.model")
        sdk = cmd("shell", "getprop", "ro.build.version.sdk")
        log = cmd("logcat", "-d", "-v", "threadtime", "-s",
                  "BProcessManager:I", "ActivityStack:I", "SplashScreen:D",
                  "BActivityManager:E", "*:S")
    except (OSError, subprocess.SubprocessError) as exc:
        parser.exit(2, "ADB unavailable or not authorized: " + str(type(exc).__name__) + "\n")
    events = []
    for line in log.splitlines():
        match = MARKER.search(line)
        if match:
            # Keep only the constrained marker and a standard timestamp, never the surrounding line.
            stamp = re.match(r"^\d\d-\d\d \d\d:\d\d:\d\d\.\d+", line)
            events.append({"time": stamp.group() if stamp else None, "event": match.group()})
    with open(args.output, "w", encoding="utf-8") as stream:
        json.dump({"captured_utc": datetime.now(timezone.utc).isoformat(), "model": model,
                   "android_sdk": sdk, "events": events,
                   "notice": "Lifecycle evidence only; manual login and playback results are separate."},
                  stream, ensure_ascii=False, indent=2)
    print(f"Exported {len(events)} filtered events to {args.output}")

if __name__ == "__main__":
    main()
