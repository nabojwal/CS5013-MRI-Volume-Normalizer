package org.cbihi.mrinormalizer.presentation.gui;

import static org.junit.jupiter.api.Assertions.*;
import java.io.IOException;
import java.io.ByteArrayOutputStream;
import org.dcm4che3.data.Attributes;
import org.dcm4che3.data.Tag;
import org.dcm4che3.data.VR;
import org.dcm4che3.data.UID;
import org.dcm4che3.io.DicomOutputStream;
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

    @Test void entirelyUnsupportedRootCreatesARejectionReport() throws Exception {
        Path in = input(), out = output();
        var unsupported = new GuiI1Scanner.Candidate("unsupported", null, in, "1.2.9",
                List.of("bad.dcm"), 1, false, "Unsupported multiframe");
        var result = new GuiI1RecursiveForwardBatch((s,i,p,pr) -> {
            throw new AssertionError("not reached");
        }).execute(scan(in, unsupported), out, m -> {});
        assertEquals(GuiI1Execution.State.REJECTED, result.state());
        try (var reports = Files.list(out)) {
            Path report = reports.filter(p -> p.getFileName().toString().startsWith(".pai-recursive-"))
                    .findFirst().orElseThrow();
            assertTrue(Files.readString(report).contains("Unsupported multiframe"));
            assertTrue(Files.readString(report).contains("SKIPPED"));
        }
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

    @Test void actualDicomPart10FilesAreDiscoveredAcrossNestedPatients() throws Exception {
        Path in = input(), out = output();
        Path t1 = Files.createDirectories(in.resolve("Patient_001/Session_01/T1"));
        Path flair = Files.createDirectories(in.resolve("Patient_002/FLAIR"));
        writeDicom(t1.resolve("image001"), "2.25.101", "2.25.201");
        writeDicom(flair.resolve("image001.dcm"), "2.25.102", "2.25.202");
        var scanned = new GuiI1Scanner().scan(GuiI1Scanner.Direction.DICOM_TO_NIFTI, in);
        assertEquals(2, scanned.candidates().size());
        assertTrue(scanned.candidates().stream().allMatch(GuiI1Scanner.Candidate::eligible));
        var result = new GuiI1RecursiveForwardBatch(successful(new ArrayList<>()))
                .execute(scanned, out, message -> {});
        assertEquals(GuiI1Execution.State.VERIFIED, result.state());
        assertTrue(Files.exists(out.resolve("Patient_001/Session_01/T1/series-2.25.201.nii")));
        assertTrue(Files.exists(out.resolve("Patient_002/FLAIR/series-2.25.202.nii")));
    }

    @Test void realF9BackendVerifiesAndPublishesANestedTwoSliceVolume() throws Exception {
        Path in = input(), out = output();
        Path series = Files.createDirectories(in.resolve("Patient_003/Visit_01/T2"));
        writeDicom(series.resolve("slice001.dcm"), "2.25.301", "2.25.401", 0.0);
        writeDicom(series.resolve("slice002.dcm"), "2.25.302", "2.25.401", 2.0);
        var scanned = new GuiI1Scanner().scan(GuiI1Scanner.Direction.DICOM_TO_NIFTI, in);
        assertEquals(1, scanned.candidates().size());
        assertTrue(scanned.candidates().getFirst().eligible());
        var result = new GuiI1Execution().executeRecursiveForGui(scanned, out, message -> {});
        assertEquals(GuiI1Execution.State.VERIFIED, result.state(), result.summary());
        Path nifti = out.resolve("Patient_003/Visit_01/T2/series-2.25.401.nii");
        assertTrue(Files.isRegularFile(nifti));
        byte[] b = Files.readAllBytes(nifti);
        assertEquals(352 + 8 * Short.BYTES, b.length);
        java.nio.ByteBuffer header = java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        assertEquals(2, header.getShort(42));
        assertEquals(2, header.getShort(44));
        assertEquals(2, header.getShort(46));
        assertEquals(1, header.getShort(352)); // raw sample from first synthetic slice
        assertEquals(4, header.getShort(358));
    }

    private static void writeDicom(Path path, String sopUid, String seriesUid) throws Exception {
        writeDicom(path, sopUid, seriesUid, 0.0);
    }

    private static void writeDicom(Path path, String sopUid, String seriesUid, double z) throws Exception {
        Attributes a = new Attributes();
        a.setString(Tag.SOPClassUID, VR.UI, UID.MRImageStorage);
        a.setString(Tag.SOPInstanceUID, VR.UI, sopUid);
        a.setString(Tag.StudyInstanceUID, VR.UI, "2.25.100");
        a.setString(Tag.SeriesInstanceUID, VR.UI, seriesUid);
        a.setString(Tag.FrameOfReferenceUID, VR.UI, "2.25.300");
        a.setString(Tag.Modality, VR.CS, "MR");
        a.setInt(Tag.Rows, VR.US, 2);
        a.setInt(Tag.Columns, VR.US, 2);
        a.setString(Tag.PixelSpacing, VR.DS, "1", "1");
        a.setString(Tag.ImageOrientationPatient, VR.DS, "1", "0", "0", "0", "1", "0");
        a.setString(Tag.ImagePositionPatient, VR.DS, "0", "0", Double.toString(z));
        a.setString(Tag.SpacingBetweenSlices, VR.DS, "2");
        a.setString(Tag.PhotometricInterpretation, VR.CS, "MONOCHROME2");
        a.setInt(Tag.SamplesPerPixel, VR.US, 1);
        a.setInt(Tag.BitsAllocated, VR.US, 16);
        a.setInt(Tag.BitsStored, VR.US, 16);
        a.setInt(Tag.HighBit, VR.US, 15);
        a.setInt(Tag.PixelRepresentation, VR.US, 0);
        a.setBytes(Tag.PixelData, VR.OW, new byte[] {1,0,2,0,3,0,4,0});
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DicomOutputStream dicom = new DicomOutputStream(bytes, UID.ExplicitVRLittleEndian)) {
            dicom.writeFileMetaInformation(a.createFileMetaInformation(UID.ExplicitVRLittleEndian));
            dicom.writeDataset(null, a);
        }
        Files.write(path, bytes.toByteArray());
    }
}
