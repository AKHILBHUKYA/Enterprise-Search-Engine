package com.paarth.engine.storage;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Owns the single backing file for the database and translates page IDs
 * into byte offsets. This is the ONLY class allowed to touch the raw file.
 * Every other component (buffer pool, WAL) goes through this.
 *
 * Page ID 0, 1, 2, ... map to byte offsets 0, PAGE_SIZE, 2*PAGE_SIZE, ...
 */
public class DiskManager implements AutoCloseable {

    private final RandomAccessFile dbFile;
    private final FileChannel channel;
    private final AtomicInteger nextPageId;

    public DiskManager(String dbFilePath) throws IOException {
        this.dbFile = new RandomAccessFile(dbFilePath, "rw");
        this.channel = dbFile.getChannel();
        long fileLength = dbFile.length();
        int existingPageCount = (int) (fileLength / Page.PAGE_SIZE);
        this.nextPageId = new AtomicInteger(existingPageCount);
    }

    public int allocatePage() {
        return nextPageId.getAndIncrement();
    }

    public synchronized Page readPage(int pageId) throws IOException {
        long offset = (long) pageId * Page.PAGE_SIZE;
        if (offset + Page.PAGE_SIZE > dbFile.length()) {
            throw new IOException("Attempted to read page " + pageId
                    + " which is beyond end of file");
        }
        byte[] buffer = new byte[Page.PAGE_SIZE];
        dbFile.seek(offset);
        dbFile.readFully(buffer);
        return new Page(pageId, buffer);
    }

    public synchronized void writePage(Page page) throws IOException {
        long offset = (long) page.getPageId() * Page.PAGE_SIZE;
        dbFile.seek(offset);
        dbFile.write(page.getData());
        channel.force(true);
        page.clearDirty();
    }

    public synchronized long getFileSizeInPages() throws IOException {
        return dbFile.length() / Page.PAGE_SIZE;
    }

    @Override
    public void close() throws IOException {
        channel.close();
        dbFile.close();
    }
}