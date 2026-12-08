package com.paarth.engine.wal;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Owns the write-ahead log file. Every modification to a page must be
 * appended here -- and flushed to disk -- BEFORE the corresponding page
 * write happens. This ordering is what "write-ahead" means, and it's the
 * foundation crash recovery depends on: if the process dies mid-write, the
 * log has a durable record of what was supposed to happen, and it can be
 * replayed on restart.
 *
 * This is intentionally the simplest possible WAL: append-only, no
 * checkpointing yet, no undo/redo logic yet -- just durable, ordered
 * logging and the ability to read every record back. Checkpointing and
 * actual recovery (replaying records into page state) come next.
 */
public class WriteAheadLog implements AutoCloseable {

    private final RandomAccessFile logFile;
    private final FileChannel channel;
    private final AtomicLong nextLsn;

    public WriteAheadLog(String logFilePath) throws IOException {
        this.logFile = new RandomAccessFile(logFilePath, "rw");
        this.channel = logFile.getChannel();
        long maxLsn = -1;
        for (LogRecord record : readAll()) {
            if (record.getLsn() > maxLsn) {
                maxLsn = record.getLsn();
            }
        }
        this.nextLsn = new AtomicLong(maxLsn + 1);
    }

    /**
     * Appends a record to the log and forces it to disk before returning.
     * This fsync is non-negotiable -- it's the durability guarantee the
     * rest of the system relies on. Returns the LSN assigned to this record.
     */
    public synchronized long append(long txnId, int pageId, byte[] beforeImage, byte[] afterImage)
            throws IOException {
        Objects.requireNonNull(beforeImage, "beforeImage must not be null");
        Objects.requireNonNull(afterImage, "afterImage must not be null");

        long lsn = nextLsn.getAndIncrement();
        LogRecord record = new LogRecord(lsn, txnId, pageId, beforeImage, afterImage);
        byte[] data = record.serialize();

        ByteBuffer lengthPrefix = ByteBuffer.allocate(4);
        lengthPrefix.putInt(data.length);

        logFile.seek(logFile.length());
        logFile.write(lengthPrefix.array());
        logFile.write(data);
        channel.force(true);

        return lsn;
    }

    /**
     * Reads every record currently in the log file, in the order they
     * were written. Used both by tests (to verify durability) and later
     * by the recovery process (to replay history on startup).
     */
    public synchronized List<LogRecord> readAll() throws IOException {
        List<LogRecord> records = new ArrayList<>();
        long fileLength = logFile.length();
        logFile.seek(0);

        long position = 0;
        while (position < fileLength) {
            byte[] lengthBytes = new byte[4];
            logFile.readFully(lengthBytes);
            int recordLength = ByteBuffer.wrap(lengthBytes).getInt();

            byte[] recordBytes = new byte[recordLength];
            logFile.readFully(recordBytes);

            records.add(LogRecord.deserialize(ByteBuffer.wrap(recordBytes)));
            position += 4 + recordLength;
        }
        return records;
    }

    @Override
    public void close() throws IOException {
        channel.close();
        logFile.close();
    }
}
