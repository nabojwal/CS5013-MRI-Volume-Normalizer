package org.cbihi.mrinormalizer.presentation.gui;

import static org.junit.jupiter.api.Assertions.*;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Contract tests for recursive forward batch orchestration; mock runners do not verify imaging. */
final class GuiI1RecursiveForwardBatchTest {
    @TempDir Path tmp;

    private Path input() throws IOException { return Files.createDirectory(tmp.resolve("source")); }
    private Path output() throws IOException { return Files.createDirectory(tmp.resolve("destination")); }

    private static GuiI1Scanner.Candidate candidate(Path folder, String uid) {
        return new GuiI1Scanner.Candidate("MR", null, folder, uid, List.of("image001.dcm"), 1,
                true, "Preview only; backend validation required");
    }

    private static GuiI1Scanner.ScanResult scan(Path root, GuiI1Scanner.Candidate... candidates) {
        return new GuiI1Scanner.ScanResult(GuiI1Scanner.Direction.DICOM_TO_NIFTI,
                GuiI1Scanner.InputKind.DICOM_DISCOVERY_ONLY, root, List.of(candidates));
    }

    private static GuiI1RecursiveForwardBatch.SeriesRunner successful(List<String> targets) {
        return (s, index, destination, progress) -> {
            String uid = s.candidates().get(index).seriesUid();
            String name = "series-" + uid + ".nii";
            targets.add(destination.resolve(name).toString());
            Files.writeString(destination.resolve(name), "synthetic fixture, not NIfTI");
            return new GuiI1Execution.Outcome(GuiI1Execution.State.VERIFIED,
                    GuiI1Execution.Route.F9_ONE_DICOM_SERIES, "Stub verified", destination);
        };
    }

    @Test void mirrorsDeeplyNestedSeriesAndPreservesSource() throws Exception {
        Path in = input(), out = output();
        Path nested = Files.createDirectories(in.resolve("patient/session/T1"));
        Path original = nested.resolve("image001.dcm");
        Files.writeString(original, "unchanged");
        List<String> targets = new ArrayList<>();
        var result = new GuiI1RecursiveForwardBatch(successful(targets))
                .execute(scan(in, candidate(nested, "1.2.3")), out, message -> {});
        assertEquals(GuiI1Execution.State.VERIFIED, result.state());
        assertEquals(List.of(out.resolve("patient/session/T1/series-1.2.3.nii").toString()), targets);
        assertEquals("unchanged", Files.readString(original));
    }

    @Test void directlyContainedSeriesPublishesAtOutputRoot() throws Exception {
        Path in = input(), out = output();
        var result = new GuiI1RecursiveForwardBatch(successful(new ArrayList<>()))
                .execute(scan(in, candidate(in, "1.2.3")), out, message -> {});
        assertEquals(GuiI1Execution.State.VERIFIED, result.state());
        assertTrue(Files.exists(out.resolve("series-1.2.3.nii")));
    }

    @Test void automaticallyProcessesMoreThanSixteenSeriesInDeterministicOrder() throws Exception {
        Path in = input(), out = output();
        List<GuiI1Scanner.Candidate> candidates = new ArrayList<>();
        for (int i = 17; i >= 1; i--) {
            Path nested = Files.createDirectory(in.resolve("p" + String.format("%02d", i)));
            candidates.add(candidate(nested, "1.2." + i));
        }
        List<String> targets = new ArrayList<>();
        var result = new GuiI1RecursiveForwardBatch(successful(targets))
                .execute(new GuiI1Scanner.ScanResult(GuiI1Scanner.Direction.DICOM_TO_NIFTI,
                        GuiI1Scanner.InputKind.DICOM_DISCOVERY_ONLY, in, candidates), out, m -> {});
        assertEquals(GuiI1Execution.State.VERIFIED, result.state());
        assertEquals(17, targets.size());
        assertTrue(targets.getFirst().contains("p01"));
        assertTrue(targets.getLast().contains("p17"));
    }

    @Test void separateSeriesInSameFolderHaveDistinctOutputs() throws Exception {
        Path in = input(), out = output();
        var result = new GuiI1RecursiveForwardBatch(successful(new ArrayList<>()))
                .execute(scan(in, candidate(in, "1.2.3"), candidate(in, "1.2.4")), out, m -> {});
        assertEquals(GuiI1Execution.State.VERIFIED, result.state());
        assertTrue(Files.isRegularFile(out.resolve("series-1.2.3.nii")));
        assertTrue(Files.isRegularFile(out.resolve("series-1.2.4.nii")));
    }

    @Test void existingOutputCollisionRejectsWithoutDispatch() throws Exception {
        Path in = input(), out = output();
        Files.writeString(out.resolve("series-1.2.3.nii"), "do not overwrite");
        AtomicInteger invoked = new AtomicInteger();
        var result = new GuiI1RecursiveForwardBatch((s,i,p,pr) -> {
            invoked.incrementAndGet(); throw new AssertionError("not reached");
        }).execute(scan(in, candidate(in, "1.2.3")), out, m -> {});
        assertEquals(GuiI1Execution.State.REJECTED, result.state());
        assertEquals(0, invoked.get());
        assertEquals("do not overwrite", Files.readString(out.resolve("series-1.2.3.nii")));
    }

    @Test void collidingSeriesIdentifiersRejectBeforeOutputCreation() throws Exception {
        Path in = input(), out = output();
        var result = new GuiI1RecursiveForwardBatch((s,i,p,pr) -> {
            throw new AssertionError("not reached");
        }).execute(scan(in, candidate(in, "1.2.3"), candidate(in, "1.2.3")), out, m -> {});
        assertEquals(GuiI1Execution.State.REJECTED, result.state());
        assertFalse(Files.exists(out.resolve("series-1.2.3.nii")));
    }

    @Test void nestedOutputWithinInputIsRejected() throws Exception {
        Path in = input();
        Path out = Files.createDirectory(in.resolve("output"));
        var result = new GuiI1RecursiveForwardBatch(successful(new ArrayList<>()))
                .execute(scan(in, candidate(in, "1.2.3")), out, m -> {});
        assertEquals(GuiI1Execution.State.REJECTED, result.state());
    }

    @Test void outputDirectoryAliasesAreRejected() throws Exception {
        Path in = input(), out = output();
        Path link = in.resolve("alias");
        try { Files.createSymbolicLink(link, out); }
        catch (UnsupportedOperationException | IOException | SecurityException unsupported) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "Links unavailable");
        }
        var result = new GuiI1RecursiveForwardBatch(successful(new ArrayList<>()))
                .execute(scan(in, candidate(link, "1.2.3")), out, m -> {});
        assertEquals(GuiI1Execution.State.REJECTED, result.state());
    }

    @Test void multiDirectoryCandidateIsNotDispatched() throws Exception {
        Path in = input(), out = output();
        Files.createDirectories(in.resolve("one"));
        var scattered = new GuiI1Scanner.Candidate("MR", null, in, "1.2.3",
                List.of("one/image001.dcm"), 1, true, "Cross-directory");
        var result = new GuiI1RecursiveForwardBatch((s,i,p,pr) -> {
            throw new AssertionError("not reached");
        }).execute(scan(in, scattered), out, m -> {});
        assertEquals(GuiI1Execution.State.REJECTED, result.state());
    }

    @Test void unsupportedSeriesIsReportedRatherThanSilentlyDispatched() throws Exception {
        Path in = input(), out = output();
        var unsupported = new GuiI1Scanner.Candidate("unsupported", null, in, "1.2.9",
                List.of("image.dcm"), 1, false, "Unsupported multiframe");
        var result = new GuiI1RecursiveForwardBatch(successful(new ArrayList<>()))
                .execute(scan(in, candidate(in, "1.2.3"), unsupported), out, m -> {});
        assertEquals(GuiI1Execution.State.PARTIAL, result.state());
        assertTrue(Files.exists(out.resolve("series-1.2.3.nii")));
        assertFalse(Files.exists(out.resolve("series-1.2.9.nii")));
    }

    @Test void recoveryRequiredStopsFurtherDispatch() throws Exception {
        Path in = input(), out = output();
        Path a = Files.createDirectory(in.resolve("a"));
        Path b = Files.createDirectory(in.resolve("b"));
        AtomicInteger calls = new AtomicInteger();
        var result = new GuiI1RecursiveForwardBatch((s,i,p,pr) -> {
            calls.incrementAndGet();
            return new GuiI1Execution.Outcome(GuiI1Execution.State.RECOVERY_REQUIRED,
                    GuiI1Execution.Route.F9_ONE_DICOM_SERIES, "uncertain", p);
        }).execute(scan(in, candidate(a, "1.2.3"), candidate(b, "1.2.4")), out, m -> {});
        assertEquals(GuiI1Execution.State.RECOVERY_REQUIRED, result.state());
        assertEquals(1, calls.get());
    }

    @Test void verifiedResultWithoutPublishedFileIsNotTrusted() throws Exception {
        Path in = input(), out = output();
        var result = new GuiI1RecursiveForwardBatch((s,i,p,pr) ->
                new GuiI1Execution.Outcome(GuiI1Execution.State.VERIFIED,
                        GuiI1Execution.Route.F9_ONE_DICOM_SERIES, "claimed", p))
                .execute(scan(in, candidate(in, "1.2.3")), out, m -> {});
        assertEquals(GuiI1Execution.State.RECOVERY_REQUIRED, result.state());
    }

    @Test void confirmedFailureAllowsNextIndependentSeries() throws Exception {
        Path in = input(), out = output();
        Path a = Files.createDirectory(in.resolve("a"));
        Path b = Files.createDirectory(in.resolve("b"));
        AtomicInteger calls = new AtomicInteger();
        var success = successful(new ArrayList<>());
        var result = new GuiI1RecursiveForwardBatch((s,i,p,pr) -> {
            if (calls.getAndIncrement() == 0) return new GuiI1Execution.Outcome(
                    GuiI1Execution.State.FAILED, GuiI1Execution.Route.F9_ONE_DICOM_SERIES, "bad series", p);
            return success.run(s,i,p,pr);
        }).execute(scan(in, candidate(a, "1.2.3"), candidate(b, "1.2.4")), out, m -> {});
        assertEquals(GuiI1Execution.State.PARTIAL, result.state());
        assertEquals(2, calls.get());
        assertTrue(Files.exists(out.resolve("b/series-1.2.4.nii")));
    }
}
