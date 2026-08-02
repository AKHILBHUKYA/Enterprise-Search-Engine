package com.paarth.engine.storage;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

class DiskManagerTest {

    private static final String TEST_DB_FILE = "test.db";

    @AfterEach
    void cleanup() {
        new File(TEST_DB_FILE).delete();
    }

    @Test
    void writeAndReadSinglePage() throws IOException {
        try (DiskManager dm = new DiskManager(TEST_DB_FILE)) {
            int pageId = dm.allocatePage();
            Page page = new Page(pageId);

            byte[] content = "hello inventory engine".getBytes(StandardCharsets.UTF_8);
            byte[] pageData = page.getData();
            System.arraycopy(content, 0, pageData, 0, content.length);
            page.setData(pageData);

            dm.writePage(page);

            Page readBack = dm.readPage(pageId);
            byte[] readContent = Arrays.copyOfRange(readBack.getData(), 0, content.length);
            assertArrayEquals(content, readContent);
        }
    }

    @Test
    void writeReadBack1000PagesAcrossRestart() throws IOException {
        int pageCount = 1000;

        try (DiskManager dm = new DiskManager(TEST_DB_FILE)) {
            for (int i = 0; i < pageCount; i++) {
                int pageId = dm.allocatePage();
                Page page = new Page(pageId);
                byte[] data = page.getData();
                data[0] = (byte) (pageId >> 24);
                data[1] = (byte) (pageId >> 16);
                data[2] = (byte) (pageId >> 8);
                data[3] = (byte) pageId;
                page.setData(data);
                dm.writePage(page);
            }
        }

        try (DiskManager dm = new DiskManager(TEST_DB_FILE)) {
            assertEquals(pageCount, dm.getFileSizeInPages());
            for (int i = 0; i < pageCount; i++) {
                Page page = dm.readPage(i);
                byte[] data = page.getData();
                int recoveredId = ((data[0] & 0xFF) << 24) | ((data[1] & 0xFF) << 16)
                        | ((data[2] & 0xFF) << 8) | (data[3] & 0xFF);
                assertEquals(i, recoveredId, "Page " + i + " did not survive restart correctly");
            }
        }
    }

    @Test
    void readingUnallocatedPageThrows() throws IOException {
        try (DiskManager dm = new DiskManager(TEST_DB_FILE)) {
            assertThrows(IOException.class, () -> dm.readPage(999));
        }
    }

    @Test
    void allocatePageReturnsSequentialIds() throws IOException {
        try (DiskManager dm = new DiskManager(TEST_DB_FILE)) {
            int id1 = dm.allocatePage();
            int id2 = dm.allocatePage();
            int id3 = dm.allocatePage();
            assertEquals(id1 + 1, id2);
            assertEquals(id2 + 1, id3);
        }
    }
}