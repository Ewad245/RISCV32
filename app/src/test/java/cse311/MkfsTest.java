package cse311;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MkfsTest {

    @SuppressWarnings("PMD.CloseResource") // originalErr is System.err and must stay open
    @Test
    void testEmptyUserProgramsNotifiesAndPreservesExistingImage(@TempDir Path tempDir) throws Exception {
        Path emptyUserDir = Files.createDirectory(tempDir.resolve("user_programs"));
        Path existingImg = tempDir.resolve("fs.img");
        byte[] sentinel = new byte[] { 1, 2, 3, 4 };
        Files.write(existingImg, sentinel);

        PrintStream originalErr = System.err;
        ByteArrayOutputStream errCapture = new ByteArrayOutputStream();
        try (PrintStream captureStream = new PrintStream(errCapture, true, StandardCharsets.UTF_8)) {
            System.setErr(captureStream);
            Mkfs.main(new String[] { existingImg.toString(), emptyUserDir.toString() });
        } finally {
            System.setErr(originalErr);
        }

        String warning = errCapture.toString(StandardCharsets.UTF_8);
        byte[] actual = Files.readAllBytes(existingImg);
        assertAll("emptyUserProgramsPreservesImage",
            () -> assertTrue(warning.contains("No user programs found"), "Should warn when user_programs is empty"),
            () -> assertEquals(sentinel.length, actual.length, "Existing fs.img should be preserved intact")
        );
    }

    @Test
    void testBuildsImageWithFiles(@TempDir Path tempDir) throws Exception {
        Path userDir = Files.createDirectory(tempDir.resolve("user_programs"));
        Files.writeString(userDir.resolve("hello"), "hello-rv32", StandardCharsets.UTF_8);
        Path outImg = tempDir.resolve("fs.img");

        Mkfs.main(new String[] { outImg.toString(), userDir.toString() });

        long size = Files.size(outImg);
        assertEquals((long) Mkfs.NBLOCKS * Mkfs.BSIZE, size, "Generated fs.img should match NBLOCKS * BSIZE");
    }
}
