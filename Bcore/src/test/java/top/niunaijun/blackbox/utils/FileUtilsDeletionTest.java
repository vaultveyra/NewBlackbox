package top.niunaijun.blackbox.utils;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.file.Files;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class FileUtilsDeletionTest {
    @Rule
    public final TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void absentTargetIsIdempotentSuccess() throws Exception {
        File root = temporaryFolder.newFolder("root");
        File target = new File(root, "missing");
        assertTrue(FileUtils.deleteDirVerifiedUnderRoot(target, root));
        assertFalse(target.exists());
    }

    @Test
    public void recursivelyDeletesTargetAndVerifiesAbsence() throws Exception {
        File root = temporaryFolder.newFolder("root");
        File target = new File(root, "package");
        File nested = new File(target, "databases");
        assertTrue(nested.mkdirs());
        File data = new File(nested, "fixture.db");
        try (FileOutputStream output = new FileOutputStream(data)) {
            output.write(new byte[]{1, 2, 3});
        }

        assertTrue(FileUtils.deleteDirVerifiedUnderRoot(target, root));
        assertFalse(target.exists());
        assertTrue(root.exists());
    }

    @Test
    public void rejectsTargetOutsideAllowedRoot() throws Exception {
        File root = temporaryFolder.newFolder("root");
        File outside = temporaryFolder.newFolder("outside");
        File target = new File(outside, "keep.txt");
        try (FileOutputStream output = new FileOutputStream(target)) {
            output.write(1);
        }

        assertFalse(FileUtils.deleteDirVerifiedUnderRoot(target, root));
        assertTrue(target.exists());
    }

    @Test
    public void refusesToDeleteAllowedRootItself() throws Exception {
        File root = temporaryFolder.newFolder("root");
        assertFalse(FileUtils.deleteDirVerifiedUnderRoot(root, root));
        assertTrue(root.exists());
    }

    @Test
    public void refusesSymlinkWithoutFollowingItOutsideRoot() throws Exception {
        File root = temporaryFolder.newFolder("root");
        File packageDir = new File(root, "package");
        assertTrue(packageDir.mkdirs());
        File outside = temporaryFolder.newFolder("outside");
        File victim = new File(outside, "victim.txt");
        try (FileOutputStream output = new FileOutputStream(victim)) {
            output.write(7);
        }
        File link = new File(packageDir, "linked");
        Files.createSymbolicLink(link.toPath(), victim.toPath());

        assertFalse(FileUtils.deleteDirVerifiedUnderRoot(packageDir, root));
        assertTrue(victim.exists());
        assertTrue(link.exists());
    }
}
