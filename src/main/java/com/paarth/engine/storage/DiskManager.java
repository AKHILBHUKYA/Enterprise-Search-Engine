
package com.paarth.engine.storage;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

public class DiskManager implements AutoCloseable {

    private final RandomAccessFile dbFile;
    private final FileChannel channel;
    private final AtomicInteger nextPageId;

    public DiskManager(String dbFilePath) throws IOException {

        if (dbFilePath == null || dbFilePath.isBlank()) {
            throw new IllegalArgumentException("Database file path cannot be empty");
        }

        Path path = Path.of(dbFilePath).toAbsolutePath();
        Path parent = path.getParent();

        if (parent != null) {
            Files.createDirectories(parent);
        }

        this.dbFile = new RandomAccessFile(path.toFile(), "rw");
        this.channel = dbFile.getChannel();

        long fileLength = dbFile.length();

        if (fileLength % Page.PAGE_SIZE != 0) {
            dbFile.close();
            throw new IOException("Database file is corrupted: incomplete page detected");
        }

        int existingPageCount = Math.toIntExact(fileLength / Page.PAGE_SIZE);
        this.nextPageId = new AtomicInteger(existingPageCount);
    }

    public int allocatePage() {
        return nextPageId.getAndIncrement();
    }

    public synchronized Page readPage(int pageId) throws IOException {

        if (pageId < 0) {
            throw new IllegalArgumentException("Page ID cannot be negative");
        }

        long offset = (long) pageId * Page.PAGE_SIZE;

        if (offset + Page.PAGE_SIZE > dbFile.length()) {
            throw new IOException("Page " + pageId + " does not exist");
        }

        byte[] buffer = new byte[Page.PAGE_SIZE];

        dbFile.seek(offset);
        dbFile.readFully(buffer);

        return new Page(pageId, buffer);
    }

    public synchronized void writePage(Page page) throws IOException {

        if (page == null) {
            throw new IllegalArgumentException("Page cannot be null");
        }

        int pageId = page.getPageId();

        if (pageId < 0) {
            throw new IllegalArgumentException("Page ID cannot be negative");
        }

        byte[] data = page.getData();

        if (data == null || data.length != Page.PAGE_SIZE) {
            throw new IOException("Invalid page data size");
        }

        long offset = (long) pageId * Page.PAGE_SIZE;

        dbFile.seek(offset);
        dbFile.write(data);

        channel.force(true);

        nextPageId.updateAndGet(current ->
                Math.max(current, pageId + 1));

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
