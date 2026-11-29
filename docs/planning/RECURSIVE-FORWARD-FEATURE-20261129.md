# Recursive DICOM → NIfTI conversion — feature branch

**Branch:** `feature/recursive-dicom-nifti-hierarchy`  
**Base:** `4710f7be405a3a40d3fcde4ff18b007830c071c9`

This development branch is separate from the accepted submission baseline and is not merged.

## User workflow

In the DICOM → NIfTI tab, choose an **input root directory** and an **independent existing output root directory**. Inspection recursively identifies conventional single-frame MR DICOM series within the current bounded discovery policy. Clicking **Convert** automatically processes all eligible series in deterministic source-relative folder / Series Instance UID order. Ineligible series are reported as skipped.

For example:

```text
InputRoot/Patient_001/Session_01/T1/image001.dcm
InputRoot/Patient_002/FLAIR/image001.dcm

OutputRoot/Patient_001/Session_01/T1/series-<SeriesInstanceUID>.nii
OutputRoot/Patient_002/FLAIR/series-<SeriesInstanceUID>.nii
```

Each distinct eligible series in the same input directory gets its own UID-derived filename. No source DICOM files are copied into the public output hierarchy. A hidden `.pai-recursive-*.csv` report is created in the output root and lists source-relative locations, series UIDs, targets and individual outcomes. Existing F9 and GUI evidence remain in the backend's dedicated private directories.

## Architecture

The new `GuiI1RecursiveForwardBatch` is an orchestration wrapper. It does not decode DICOM pixels or write NIfTI voxels. Every eligible series is routed individually through `GuiI1Execution` and the existing F9 → F8 reopen/compare/verified-publish sequence, without relaxing the existing FBO limit. Its prepared series is named `series-<SeriesInstanceUID>` to obtain an unambiguous output filename.

Inputs are never modified. Recursion does not add min–max normalization, Z-score normalization, resampling, or contrast adjustment.

## Safety and existing limits

- Existing discovery limits: maximum 8 directory levels, 10,000 files, 64 MiB per inspected DICOM file, 512 MiB per series, with existing total snapshot constraints.
- The original GUI snapshot and immutable-copy preparation are revalidated for each series.
- Output root must be pre-existing, local, qualified and independent of the input tree.
- Reject links, aliases, output path escapes, collisions, and pre-existing target files; do not silently truncate.
- Process sequentially. A confirmed failed/rejected series can be followed by another; uncertainty/recovery or interruption halts further dispatch.
- Files may be published only when the existing backend returns a verified status. Absence of the expected output after a claimed verified outcome escalates to recovery required.
- No attempt is made to join one series fragmented across multiple folders.

The current per-series preparation repeatedly checks the source-root snapshot, prioritizing identity safety over performance. Very large input trees may take considerably longer than flat conversion. Path-depth and Windows NTFS requirements remain enforced.

## Test and acceptance status

Focused contract tests cover hierarchy mapping, >16 eligible series, same-folder series, collision preflight, input/output overlap, uncertain publication, partial processing and synthetic DICOM Part 10 discovery. Synthetic mock runners verify orchestration only; they are **not** evidence of F8 image validity. Real output verification must be demonstrated using the actual backend and a qualified filesystem.

Run on a Java 21 / Maven environment:

```powershell
mvn.cmd "-Dtest=GuiI1RecursiveForwardBatchTest" test
mvn.cmd "-Dtest=GuiI1AutomaticDiscoveryTest" test
mvn.cmd test
```

Also run a real nested DICOM series conversion from the GUI, confirm the generated NIfTI paths, inspect F8 verification evidence, and check representative voxel, geometry, and scaling equality. Do not claim feature acceptance until focused tests, applicable full regressions and a real backend demo pass.

The NIfTI → DICOM flow is outside this feature and must remain unchanged.
