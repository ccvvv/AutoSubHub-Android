#!/usr/bin/env python3
"""Apply the AutoSubHub TCP bandwidth-limiter patch to sing-box v1.14.11."""
# Anchor checks are intentionally exact: fail closed on upstream source drift.
from pathlib import Path
import shutil
import sys

root = Path(sys.argv[1]).resolve()
patch_root = Path(__file__).resolve().parents[1] / "patches" / "sing-box-v1.14.11"

def replace_once(path: str, old: str, new: str) -> None:
    file = root / path
    source = file.read_text(encoding="utf-8")
    count = source.count(old)
    if count != 1:
        raise SystemExit(f"{path}: expected exactly one patch anchor, found {count}: {old[:100]!r}")
    file.write_text(source.replace(old, new, 1), encoding="utf-8")

replace_once("common/networkquality/networkquality.go",
"""type Result struct {
\tDownloadCapacity         int64
\tUploadCapacity           int64
\tDownloadRPM              int32
\tUploadRPM                int32
\tIdleLatencyMs            int32
\tDownloadCapacityAccuracy Accuracy
\tUploadCapacityAccuracy   Accuracy
\tDownloadRPMAccuracy      Accuracy
\tUploadRPMAccuracy        Accuracy
}""",
"""type Result struct {
\tDownloadCapacity         int64
\tUploadCapacity           int64
\tDownloadRPM              int32
\tUploadRPM                int32
\tIdleLatencyMs            int32
\tDownloadCapacityAccuracy Accuracy
\tUploadCapacityAccuracy   Accuracy
\tDownloadRPMAccuracy      Accuracy
\tUploadRPMAccuracy        Accuracy
\tDownloadLimiter          LimiterStats
\tUploadLimiter            LimiterStats
}""")

replace_once("common/networkquality/networkquality.go",
"""type Options struct {
\tConfigURL            string
\tHTTPClient           *http.Client
\tNewMeasurementClient MeasurementClientFactory
\tSerial               bool
\tMaxRuntime           time.Duration
\tOnProgress           func(Progress)
\tContext              context.Context
}""",
"""type Options struct {
\tConfigURL            string
\tHTTPClient           *http.Client
\tNewMeasurementClient MeasurementClientFactory
\tSerial               bool
\tMaxRuntime           time.Duration
\tOnProgress           func(Progress)
\tContext              context.Context
\tDownloadLimitBPS     int64
\tUploadLimitBPS       int64
}""")

replace_once("common/networkquality/networkquality.go",
"""\tfactory := options.NewMeasurementClient
\tif factory == nil {
\t\tfactory = defaultMeasurementClientFactory(options.HTTPClient)
\t}""",
"""\tif options.DownloadLimitBPS < 0 || options.UploadLimitBPS < 0 {
\t\treturn nil, E.New("bandwidth limits must not be negative")
\t}
\tif options.NewMeasurementClient != nil && (options.DownloadLimitBPS > 0 || options.UploadLimitBPS > 0) {
\t\treturn nil, E.New("bandwidth limiting currently supports TCP measurement only; HTTP/3 is not supported")
\t}
\tdownloadLimiter := newBandwidthLimiter(options.DownloadLimitBPS)
\tuploadLimiter := newBandwidthLimiter(options.UploadLimitBPS)
\tfactory := options.NewMeasurementClient
\tif factory == nil {
\t\tfactory = defaultMeasurementClientFactory(options.HTTPClient, downloadLimiter, uploadLimiter)
\t}""")

replace_once("common/networkquality/networkquality.go",
"""\t\tDownloadRPMAccuracy:      download.rpmAccuracy,
\t\tUploadRPMAccuracy:        upload.rpmAccuracy,
\t}""",
"""\t\tDownloadRPMAccuracy:      download.rpmAccuracy,
\t\tUploadRPMAccuracy:        upload.rpmAccuracy,
\t\tDownloadLimiter:          downloadLimiter.snapshot(),
\t\tUploadLimiter:            uploadLimiter.snapshot(),
\t}""")

replace_once("common/networkquality/http.go",
"""\treadCounters []N.CountFunc,
\twriteCounters []N.CountFunc,
) (*http.Client, error) {""",
"""\treadCounters []N.CountFunc,
\twriteCounters []N.CountFunc,
\tdownloadLimiter *bandwidthLimiter,
\tuploadLimiter *bandwidthLimiter,
) (*http.Client, error) {""")

replace_once("common/networkquality/http.go",
"""\t\tif len(readCounters) > 0 || len(writeCounters) > 0 {
\t\t\treturn sBufio.NewCounterConn(conn, readCounters, writeCounters), nil
\t\t}
\t\treturn conn, nil""",
"""\t\tif len(readCounters) > 0 || len(writeCounters) > 0 {
\t\t\tconn = sBufio.NewCounterConn(conn, readCounters, writeCounters)
\t\t}
\t\t// Idle/probe connections have no counters and deliberately remain unlimited.
\t\tvar readLimiter, writeLimiter *bandwidthLimiter
\t\tif len(readCounters) > 0 {
\t\t\treadLimiter = downloadLimiter
\t\t}
\t\tif len(writeCounters) > 0 {
\t\t\twriteLimiter = uploadLimiter
\t\t}
\t\tif readLimiter != nil || writeLimiter != nil {
\t\t\tconn = newLimitedConn(conn, readLimiter, writeLimiter)
\t\t}
\t\treturn conn, nil""")

replace_once("common/networkquality/http.go",
"""func defaultMeasurementClientFactory(baseClient *http.Client) MeasurementClientFactory {
\treturn func(connectEndpoint string, singleConnection, disableKeepAlives bool, readCounters, writeCounters []N.CountFunc) (*http.Client, error) {
\t\treturn newMeasurementClient(baseClient, connectEndpoint, singleConnection, disableKeepAlives, readCounters, writeCounters)
\t}
}""",
"""func defaultMeasurementClientFactory(baseClient *http.Client, downloadLimiter, uploadLimiter *bandwidthLimiter) MeasurementClientFactory {
\treturn func(connectEndpoint string, singleConnection, disableKeepAlives bool, readCounters, writeCounters []N.CountFunc) (*http.Client, error) {
\t\treturn newMeasurementClient(baseClient, connectEndpoint, singleConnection, disableKeepAlives, readCounters, writeCounters, downloadLimiter, uploadLimiter)
\t}
}""")

replace_once("cmd/sing-box/cmd_tools_networkquality.go",
'''import (
\t"fmt"
\t"os"''',
'''import (
\t"encoding/json"
\t"fmt"
\t"os"''')

replace_once("cmd/sing-box/cmd_tools_networkquality.go",
"""\tcommandNetworkQualityFlagHTTP3      bool
)""",
"""\tcommandNetworkQualityFlagHTTP3      bool
\tcommandNetworkQualityFlagDownloadLimitBPS int64
\tcommandNetworkQualityFlagUploadLimitBPS   int64
)""")

replace_once("cmd/sing-box/cmd_tools_networkquality.go",
"""\tcommandNetworkQuality.Flags().BoolVar(
\t\t&commandNetworkQualityFlagHTTP3,
\t\t"http3", false,
\t\t"Use HTTP/3 (QUIC) for measurement traffic",
\t)""",
"""\tcommandNetworkQuality.Flags().Int64Var(
\t\t&commandNetworkQualityFlagDownloadLimitBPS,
\t\t"download-limit-bps", 0,
\t\t"Shared per-process download bandwidth limit in bits per second (TCP only)",
\t)
\tcommandNetworkQuality.Flags().Int64Var(
\t\t&commandNetworkQualityFlagUploadLimitBPS,
\t\t"upload-limit-bps", 0,
\t\t"Shared per-process upload bandwidth limit in bits per second (TCP only)",
\t)
\tcommandNetworkQuality.Flags().BoolVar(
\t\t&commandNetworkQualityFlagHTTP3,
\t\t"http3", false,
\t\t"Use HTTP/3 (QUIC) for measurement traffic",
\t)""")

replace_once("cmd/sing-box/cmd_tools_networkquality.go",
"""\tif err != nil {
\t\treturn err
\t}

\tfmt.Fprintln(os.Stderr, "==== NETWORK QUALITY TEST ====")""",
"""\tif err != nil {
\t\treturn err
\t}
\tif commandNetworkQualityFlagHTTP3 && (commandNetworkQualityFlagDownloadLimitBPS > 0 || commandNetworkQualityFlagUploadLimitBPS > 0) {
\t\treturn fmt.Errorf("bandwidth limiting currently supports TCP measurement only; disable --http3")
\t}

\tfmt.Fprintln(os.Stderr, "==== NETWORK QUALITY TEST ====")""")

replace_once("cmd/sing-box/cmd_tools_networkquality.go",
"""\t\tMaxRuntime:           time.Duration(commandNetworkQualityFlagMaxRuntime) * time.Second,
\t\tContext:              globalCtx,""",
"""\t\tMaxRuntime:           time.Duration(commandNetworkQualityFlagMaxRuntime) * time.Second,
\t\tContext:              globalCtx,
\t\tDownloadLimitBPS:     commandNetworkQualityFlagDownloadLimitBPS,
\t\tUploadLimitBPS:       commandNetworkQualityFlagUploadLimitBPS,""")

replace_once("cmd/sing-box/cmd_tools_networkquality.go",
"""\tfmt.Fprintf(os.Stderr, "Upload Responsiveness:   %-20s Accuracy: %s\\n", fmt.Sprintf("%d RPM", result.UploadRPM), result.UploadRPMAccuracy)
\treturn nil""",
"""\tfmt.Fprintf(os.Stderr, "Upload Responsiveness:   %-20s Accuracy: %s\\n", fmt.Sprintf("%d RPM", result.UploadRPM), result.UploadRPMAccuracy)
\tif result.DownloadLimiter.Enabled {
\t\tstats, _ := json.Marshal(result.DownloadLimiter)
\t\tfmt.Fprintf(os.Stderr, "AUTOSUBHUB_NQ_LIMITER_DOWNLOAD=%s\\n", stats)
\t}
\tif result.UploadLimiter.Enabled {
\t\tstats, _ := json.Marshal(result.UploadLimiter)
\t\tfmt.Fprintf(os.Stderr, "AUTOSUBHUB_NQ_LIMITER_UPLOAD=%s\\n", stats)
\t}
\treturn nil""")

destination = root / "common/networkquality/bandwidth_limiter.go"
shutil.copyfile(patch_root / "bandwidth_limiter.go", destination)
shutil.copyfile(patch_root / "bandwidth_limiter_test.go", root / "common/networkquality/bandwidth_limiter_test.go")
print("Applied AutoSubHub Network Quality limiter patch to sing-box v1.14.11")
