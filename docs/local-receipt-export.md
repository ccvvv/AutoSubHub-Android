# Local Receipt Export

The Android client can export one local probe receipt bundle from **Local Receipt Manager**.

## Export format

Choose **Export full receipt (ZIP)** for a task. Android's system document picker asks where to save the archive. The ZIP contains exactly:

- `receipt.json` — probe results and task metadata.
- `receipt.manifest.json` — node ID/name mapping for interpreting results.
- `receipt.candidate.yaml` — the candidate snapshot used by the probe.

The export action is read-only. It does not upload, delete, mark processed, advance the upload cursor, or modify the local receipt files. If any of the three required files is missing, export is refused rather than creating an incomplete archive.

The saved ZIP can be attached to a message or shared with another app using Android's file picker/share UI. Keep the archive private: node endpoints and diagnostic metadata may be sensitive.
