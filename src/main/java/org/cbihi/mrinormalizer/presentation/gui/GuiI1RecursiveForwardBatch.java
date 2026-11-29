package org.cbihi.mrinormalizer.presentation.gui;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * GUI-owned, bounded sequential wrapper around the accepted single-series F9 path.
 * Only a VERIFIED backend result with a present, non-linked published output counts.
 * Does not decode, scale, resample, or write MRI voxels.
 */
public final class GuiI1RecursiveForwardBatch {
    @FunctionalInterface
    interface SeriesRunner {
        GuiI1Execution.Outcome run(GuiI1Scanner.ScanResult scan, int index, Path directory,
                                   GuiI1Execution.Progress progress) throws IOException;
    }

    private record Job(int index, String relative, String uid, Path directory, Path target) {}
    private record Entry(String relative, String uid, Path target, String state, String detail) {}

    private final SeriesRunner runner;

    public GuiI1RecursiveForwardBatch(GuiI1Execution execution) {
        this(Objects.requireNonNull(execution)::executeRecursiveSeries);
    }

    GuiI1RecursiveForwardBatch(SeriesRunner runner) {
        this.runner = Objects.requireNonNull(runner);
    }

    public GuiI1Execution.Outcome execute(GuiI1Scanner.ScanResult scan, Path selectedOutput,
                                           GuiI1Execution.Progress progress) throws IOException {
        Objects.requireNonNull(scan);
        Objects.requireNonNull(selectedOutput);
        Objects.requireNonNull(progress);
        Path output = selectedOutput.toAbsolutePath().normalize();
        var route = GuiI1Execution.Route.RECURSIVE_SEQUENTIAL_DICOM_BATCH;
        List<Job> jobs = new ArrayList<>();
        List<Entry> entries = new ArrayList<>();
        try {
            if (scan.direction() != GuiI1Scanner.Direction.DICOM_TO_NIFTI
                    || !Files.isDirectory(scan.input(), LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Recursive processing requires a DICOM input directory");
            Path input = scan.input().toAbsolutePath().normalize();
            GuiI1Execution.validateOutput(scan, output, GuiI1Execution.Route.F9_ONE_DICOM_SERIES);
            if (!input.toRealPath().equals(input))
                throw new IOException("Input root identity differs from requested path");
            Set<String> outputKeys = new HashSet<>();
            for (int i = 0; i < scan.candidates().size(); i++) {
                var candidate = scan.candidates().get(i);
                Path folder = candidate.directory().toAbsolutePath().normalize();
                String relative = input.relativize(folder).toString();
                if (!candidate.eligible() || !singlePhysicalDirectory(candidate)) {
                    entries.add(new Entry(relative, candidate.seriesUid(), null, "SKIPPED",
                            candidate.eligible() ? "Series spans directories or has ambiguous members"
                                    : candidate.finding()));
                    continue;
                }
                if (!folder.startsWith(input) || !secureDirectory(input, folder))
                    throw new IOException("Unsafe candidate directory: " + relative);
                String uid = candidate.seriesUid();
                if (uid == null || uid.length() > 64 || !uid.matches("[0-9]+(?:\\.[0-9]+)*"))
                    throw new IOException("Invalid Series Instance UID");
                Path destination = output.resolve(input.relativize(folder)).normalize();
                if (!destination.startsWith(output))
                    throw new IOException("Output escapes selected root");
                Path target = destination.resolve("series-" + uid + ".nii");
                String key = Normalizer.normalize(target.toString(), Normalizer.Form.NFC)
                        .toLowerCase(Locale.ROOT);
                if (!outputKeys.add(key)) throw new IOException("Colliding series output names");
                inspectFutureDirectory(output, destination);
                if (Files.exists(target, LinkOption.NOFOLLOW_LINKS))
                    throw new IOException("Output already exists: " + target);
                // F9 creates private staging and evidence below the final directory.
                if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")
                        && destination.toString().length() + 160 > 240)
                    throw new IOException("Windows destination path exceeds F9 stage budget");
                jobs.add(new Job(i, relative, uid, destination, target));
            }
        } catch (IOException | RuntimeException rejected) {
            return new GuiI1Execution.Outcome(GuiI1Execution.State.REJECTED, route,
                    "Recursive preflight rejected: " + rejected.getMessage(), output);
        }

        jobs.sort(Comparator.comparing(Job::relative).thenComparing(Job::uid));
        if (jobs.isEmpty()) {
            // Even a fully ineligible scan needs an auditable per-series rejection record.
            try {
                Path report = writeReport(output, entries);
                progress.onEvent("Series report: " + report);
            } catch (IOException | RuntimeException uncertain) {
                return new GuiI1Execution.Outcome(GuiI1Execution.State.RECOVERY_REQUIRED, route,
                        "No eligible series; rejection report publication uncertain.", output);
            }
            return new GuiI1Execution.Outcome(GuiI1Execution.State.REJECTED, route,
                    "No executable conventional MR DICOM series within the bounded discovery profile.",
                    output);
        }

        int verified = 0, failed = 0;
        boolean uncertain = false, interrupted = false;
        for (int i = 0; i < jobs.size(); i++) {
            Job job = jobs.get(i);
            if (uncertain || interrupted) {
                entries.add(new Entry(job.relative(), job.uid(), job.target(),
                        "NOT_ATTEMPTED", "Earlier execution stopped"));
                continue;
            }
            if (Thread.currentThread().isInterrupted()) {
                interrupted = true;
                entries.add(new Entry(job.relative(), job.uid(), job.target(),
                        "NOT_ATTEMPTED", "Interrupted"));
                continue;
            }
            progress.onEvent("Recursive series " + (i + 1) + "/" + jobs.size()
                    + ": " + job.relative() + " [UID " + job.uid() + "]");
            try {
                createChildDirectories(output, job.directory());
                // Validate the newly materialized destination against existing F9 rules.
                GuiI1Execution.validateOutput(scan, job.directory(),
                        GuiI1Execution.Route.F9_ONE_DICOM_SERIES);
                GuiI1Execution.Outcome outcome =
                        runner.run(scan, job.index(), job.directory(), progress);
                if (outcome == null) throw new IOException("Backend did not return an outcome");
                if (outcome.state() == GuiI1Execution.State.VERIFIED) {
                    if (!Files.isRegularFile(job.target(), LinkOption.NOFOLLOW_LINKS)
                            || Files.isSymbolicLink(job.target())) {
                        uncertain = true;
                        entries.add(new Entry(job.relative(), job.uid(), job.target(),
                                "RECOVERY_REQUIRED", "Claimed verified output is absent or unsafe"));
                    } else {
                        verified++;
                        entries.add(new Entry(job.relative(), job.uid(), job.target(), "VERIFIED", ""));
                    }
                } else if (outcome.state() == GuiI1Execution.State.REJECTED
                        || outcome.state() == GuiI1Execution.State.FAILED) {
                    failed++;
                    entries.add(new Entry(job.relative(), job.uid(), job.target(),
                            outcome.state().name(), outcome.summary()));
                } else {
                    uncertain = outcome.state() == GuiI1Execution.State.RECOVERY_REQUIRED;
                    interrupted = outcome.state() == GuiI1Execution.State.INTERRUPTED;
                    entries.add(new Entry(job.relative(), job.uid(), job.target(),
                            outcome.state().name(), outcome.summary()));
                    if (!uncertain && !interrupted) uncertain = true;
                }
                progress.onEvent(job.relative() + " — " + entries.getLast().state());
            } catch (IOException | RuntimeException notSafe) {
                uncertain = true;
                entries.add(new Entry(job.relative(), job.uid(), job.target(),
                        "RECOVERY_REQUIRED", "Directory, backend or publication uncertainty: "
                        + notSafe.getClass().getSimpleName()));
            }
        }

        int skipped = (int) entries.stream().filter(e -> e.state().equals("SKIPPED")).count();
        GuiI1Execution.State state = uncertain ? GuiI1Execution.State.RECOVERY_REQUIRED
                : interrupted ? GuiI1Execution.State.INTERRUPTED
                : verified == jobs.size() && skipped == 0 ? GuiI1Execution.State.VERIFIED
                : verified > 0 ? GuiI1Execution.State.PARTIAL
                : GuiI1Execution.State.FAILED;
        String summary = "Recursive DICOM → NIfTI: verified " + verified + "/" + jobs.size()
                + " eligible series; failed " + failed + "; skipped " + skipped + ".";
        try {
            Path report = writeReport(output, entries);
            progress.onEvent("Series report: " + report);
        } catch (IOException | RuntimeException unknown) {
            return new GuiI1Execution.Outcome(GuiI1Execution.State.RECOVERY_REQUIRED, route,
                    summary + " Report publication uncertain; preserve the destination.", output);
        }
        return new GuiI1Execution.Outcome(state, route, summary, output);
    }

    private static boolean singlePhysicalDirectory(GuiI1Scanner.Candidate candidate) {
        if (candidate.memberNames().isEmpty()) return false;
        for (String name : candidate.memberNames()) {
            Path local;
            try { local = Path.of(name); } catch (RuntimeException bad) { return false; }
            if (local.isAbsolute() || local.getNameCount() != 1
                    || local.getFileName().toString().equals(".")
                    || local.getFileName().toString().equals("..")) return false;
        }
        return true;
    }

    private static boolean secureDirectory(Path input, Path folder) throws IOException {
        if (!folder.startsWith(input) || !Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(folder) || !folder.toRealPath().equals(folder))
            return false;
        Path current = input;
        for (Path segment : input.relativize(folder)) {
            current = current.resolve(segment);
            if (Files.isSymbolicLink(current) || !Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)
                    || !current.toRealPath().equals(current)) return false;
        }
        return true;
    }

    private static void inspectFutureDirectory(Path output, Path destination) throws IOException {
        if (!destination.startsWith(output)) throw new IOException("Output path escape");
        Path current = output;
        for (Path segment : output.relativize(destination)) {
            current = current.resolve(segment);
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isSymbolicLink(current) || !Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)
                        || !current.toRealPath().equals(current))
                    throw new IOException("Untrusted existing destination component: " + current);
            }
        }
    }

    private static void createChildDirectories(Path output, Path destination) throws IOException {
        Path current = output;
        for (Path segment : output.relativize(destination)) {
            current = current.resolve(segment);
            if (Files.notExists(current, LinkOption.NOFOLLOW_LINKS)) {
                try { Files.createDirectory(current); }
                catch (java.nio.file.FileAlreadyExistsException raced) { /* Verify below. */ }
            }
            if (Files.isSymbolicLink(current) || !Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)
                    || !current.toRealPath().equals(current))
                throw new IOException("Directory identity changed: " + current);
        }
    }

    private static String quote(String value) {
        if (value == null) return "";
        return value.replace("\\", "\\\\").replace("\r", " ").replace("\n", " ")
                .replace("\"", "\"\"");
    }

    private static Path writeReport(Path output, List<Entry> entries) throws IOException {
        Path path = output.resolve(".pai-recursive-" + UUID.randomUUID() + ".csv");
        StringBuilder csv = new StringBuilder("relativeFolder,seriesUid,target,status,detail\n");
        for (Entry e : entries)
            csv.append('"').append(quote(e.relative())).append("\",\"")
                    .append(quote(e.uid())).append("\",\"")
                    .append(quote(e.target() == null ? "" : e.target().toString())).append("\",\"")
                    .append(quote(e.state())).append("\",\"")
                    .append(quote(e.detail())).append("\"\n");
        ByteBuffer payload = StandardCharsets.UTF_8.encode(csv.toString());
        try (FileChannel channel = FileChannel.open(path,
                StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW)) {
            while (payload.hasRemaining()) channel.write(payload);
            channel.force(true);
        }
        return path;
    }
}
