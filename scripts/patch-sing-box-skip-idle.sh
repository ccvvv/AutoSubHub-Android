#!/usr/bin/env bash
set -euo pipefail

SOURCE="${1:?usage: patch-sing-box-skip-idle.sh <sing-box-source-dir>}"
python3 - "$SOURCE" <<'PY'
from pathlib import Path
import sys

root = Path(sys.argv[1])
networkquality = root / "common/networkquality/networkquality.go"
cli = root / "cmd/sing-box/cmd_tools_networkquality.go"

def replace_once(path: Path, old: str, new: str):
    text = path.read_text()
    count = text.count(old)
    if count != 1:
        raise SystemExit(f"Expected exactly one patch anchor in {path}, found {count}")
    path.write_text(text.replace(old, new, 1))

replace_once(networkquality,
'''\tMaxRuntime           time.Duration
\tOnProgress           func(Progress)''',
'''\tMaxRuntime           time.Duration
\tSkipIdleLatency      bool
\tOnProgress           func(Progress)''')

replace_once(networkquality,
'''\treport(Progress{Phase: PhaseIdle})
\tidleLatency, probeBytes, err := measureIdleLatency(ctx, factory, resolved)
\tif err != nil {
\t\treturn nil, E.Cause(err, "measure idle latency")
\t}
\treport(Progress{Phase: PhaseIdle, IdleLatencyMs: idleLatency})

\tstart = time.Now()''',
'''\tvar idleLatency int32
\tvar probeBytes int64
\tif options.SkipIdleLatency {
\t\t// Deliberately omit the five standalone idle probes. A zero probeBytes
\t\t// keeps the existing bounded active-load responsiveness probe cadence.
\t} else {
\t\treport(Progress{Phase: PhaseIdle})
\t\tidleLatency, probeBytes, err = measureIdleLatency(ctx, factory, resolved)
\t\tif err != nil {
\t\t\treturn nil, E.Cause(err, "measure idle latency")
\t\t}
\t\treport(Progress{Phase: PhaseIdle, IdleLatencyMs: idleLatency})
\t}

\tstart = time.Now()''')

replace_once(cli,
'''\tcommandNetworkQualityFlagHTTP3      bool
)''',
'''\tcommandNetworkQualityFlagHTTP3      bool
\tcommandNetworkQualityFlagSkipIdleLatency bool
)''')

replace_once(cli,
'''\tcommandNetworkQuality.Flags().BoolVar(
\t\t&commandNetworkQualityFlagHTTP3,
\t\t"http3", false,
\t\t"Use HTTP/3 (QUIC) for measurement traffic",
\t)
\tcommandTools.AddCommand(commandNetworkQuality)''',
'''\tcommandNetworkQuality.Flags().BoolVar(
\t\t&commandNetworkQualityFlagHTTP3,
\t\t"http3", false,
\t\t"Use HTTP/3 (QUIC) for measurement traffic",
\t)
\tcommandNetworkQuality.Flags().BoolVar(
\t\t&commandNetworkQualityFlagSkipIdleLatency,
\t\t"skip-idle-latency", false,
\t\t"Skip the standalone idle latency probes",
\t)
\tcommandTools.AddCommand(commandNetworkQuality)''')

replace_once(cli,
'''\t\tSerial:               commandNetworkQualityFlagSerial,
\t\tMaxRuntime:           time.Duration(commandNetworkQualityFlagMaxRuntime) * time.Second,
\t\tContext:              globalCtx,''',
'''\t\tSerial:               commandNetworkQualityFlagSerial,
\t\tMaxRuntime:           time.Duration(commandNetworkQualityFlagMaxRuntime) * time.Second,
\t\tSkipIdleLatency:      commandNetworkQualityFlagSkipIdleLatency,
\t\tContext:              globalCtx,''')

replace_once(cli,
'''\tfmt.Fprintf(os.Stderr, "Idle Latency:            %d ms\\n", result.IdleLatencyMs)''',
'''\tif result.IdleLatencyMs == 0 && commandNetworkQualityFlagSkipIdleLatency {
\t\tfmt.Fprintln(os.Stderr, "Idle Latency:            skipped")
\t} else {
\t\tfmt.Fprintf(os.Stderr, "Idle Latency:            %d ms\\n", result.IdleLatencyMs)
\t}''')

print("Applied sing-box v1.14.11 skip-idle-latency patch.")
PY

gofmt -w "$SOURCE/common/networkquality/networkquality.go" "$SOURCE/cmd/sing-box/cmd_tools_networkquality.go"
