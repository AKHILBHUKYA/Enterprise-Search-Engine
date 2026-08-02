package com.paarth.engine.wal;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * A single entry in the write-ahead log. Before any page is modified on
 * disk, a LogRecord describing that change must be written and flushed to
 * the log file first -- this is the "write-ahead" rule that makes crash
 * recovery possible.
 *
 * Each record captures enough information to redo the change (if it was
 * committed but the page write never made it to disk) or undo it (if the
 * transaction never committed).
 *
 * Wire format (all fields fixed-size except the two byte arrays, which are
 * length-prefixed):
 *   [8 bytes] lsn (long)
 *   [8 bytes] txnId (long)
 *   [4 bytes] pageId (int)
 *   [4 bytes] beforeImage length (int) + beforeImage bytes
 *   [4 bytes] afterImage length (int)  + afterImage bytes
 */
public class LogRecord {

    private final long lsn;           // Log Sequence Number -- monotonically increasing
    private final long txnId;         // which transaction made this change
    private final int pageId;         // which page was modified
    private final byte[] beforeImage; // page contents before the change (for undo)
    private final byte[] afterImage;  // page contents after the change (for redo)

    public LogRecord(long lsn, long txnId, int pageId, byte[] beforeImage, byte[] afterImage) {
        this.lsn = lsn;
        this.txnId = txnId;
        this.pageId = pageId;
        this.beforeImage = beforeImage;
        this.afterImage = afterImage;
    }

    public long getLsn() {
        return lsn;
    }

    public long getTxnId() {
        return txnId;
    }

    public int getPageId() {
        return pageId;
    }

    public byte[] getBeforeImage() {
        return beforeImage;
    }

    public byte[] getAfterImage() {
        return afterImage;
    }

    /** Serializes this record to bytes for writing to the log file. */
    public byte[] serialize() throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ByteBuffer header = ByteBuffer.allocate(8 + 8 + 4 + 4 + 4);
        header.putLong(lsn);
        header.putLong(txnId);
        header.putInt(pageId);
        header.putInt(beforeImage.length);
        header.putInt(afterImage.length);
        baos.write(header.array());
        baos.write(beforeImage);
        baos.write(afterImage);
        return baos.toByteArray();
    }

    /**
     * Deserializes one record starting at the current position of the
     * buffer. Advances the buffer's position past the record it read.
     */
    public static LogRecord deserialize(ByteBuffer buffer) {
        long lsn = buffer.getLong();
        long txnId = buffer.getLong();
        int pageId = buffer.getInt();
        int beforeLen = buffer.getInt();
        int afterLen = buffer.getInt();

        byte[] before = new byte[beforeLen];
        buffer.get(before);
        byte[] after = new byte[afterLen];
        buffer.get(after);

        return new LogRecord(lsn, txnId, pageId, before, after);
    }

    @Override
    public String toString() {
        return "LogRecord{lsn=" + lsn + ", txnId=" + txnId + ", pageId=" + pageId
            + ", beforeLen=" + beforeImage.length + ", afterLen=" + afterImage.length + "}";
    }
}