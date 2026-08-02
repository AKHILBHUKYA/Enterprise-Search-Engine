package com.paarth.engine.wal;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class WriteAheadLogTest {

    private static final String TEST_LOG_FILE = "test.wal";

    @AfterEach
    void cleanup() {
        new File(TEST_LOG_FILE).delete();
    }

    @Test
    void appendAndReadBackSingleRecord() throws IOException {
        try (WriteAheadLog wal = new WriteAheadLog(TEST_LOG_FILE)) {
            byte[] before = "old value".getBytes(StandardCharsets.UTF_8);
            byte[] after = "new value".getBytes(StandardCharsets.UTF_8);

            long lsn = wal.append(1L, 42, before, after);
            assertEquals(0L, lsn);

            List<LogRecord> records = wal.readAll();
            assertEquals(1, records.size());
            assertEquals(42, records.get(0).getPageId());
            assertArrayEquals(before, records.get(0).getBeforeImage());
            assertArrayEquals(after, records.get(0).getAfterImage());
        }
    }

    @Test
    void lsnsAreMonotonicallyIncreasing() throws IOException {
        try (WriteAheadLog wal = new WriteAheadLog(TEST_LOG_FILE)) {
            long lsn1 = wal.append(1L, 1, new byte[0], "a".getBytes());
            long lsn2 = wal.append(1L, 2, new byte[0], "b".getBytes());
            long lsn3 = wal.append(2L, 1, new byte[0], "c".getBytes());

            assertEquals(0L, lsn1);
            assertEquals(1L, lsn2);
            assertEquals(2L, lsn3);
        }
    }

    @Test
    void recordsSurviveRestart() throws IOException {
        try (WriteAheadLog wal = new WriteAheadLog(TEST_LOG_FILE)) {
            wal.append(1L, 10, "a-before".getBytes(), "a-after".getBytes());
            wal.append(1L, 11, "b-before".getBytes(), "b-after".getBytes());
            wal.append(2L, 10, "c-before".getBytes(), "c-after".getBytes());
        }

        try (WriteAheadLog wal = new WriteAheadLog(TEST_LOG_FILE)) {
            List<LogRecord> records = wal.readAll();
            assertEquals(3, records.size());

            assertEquals(10, records.get(0).getPageId());
            assertEquals(1L, records.get(0).getTxnId());
            assertArrayEquals("a-after".getBytes(), records.get(0).getAfterImage());

            assertEquals(11, records.get(1).getPageId());
            assertEquals(2L, records.get(2).getTxnId());

            long newLsn = wal.append(3L, 20, new byte[0], "d".getBytes());
            assertEquals(3L, newLsn);
        }
    }

    @Test
    void emptyLogReadsBackNoRecords() throws IOException {
        try (WriteAheadLog wal = new WriteAheadLog(TEST_LOG_FILE)) {
            List<LogRecord> records = wal.readAll();
            assertTrue(records.isEmpty());
        }
    }
}