package com.paarth.engine.storage;

import java.util.Arrays;

/**
 * Fixed-size unit of disk I/O. Every page on disk and in the buffer pool
 * is exactly PAGE_SIZE bytes. Higher layers (B+Tree nodes, WAL records)
 * serialize themselves into this raw byte array.
 */
public class Page {

    public static final int PAGE_SIZE = 4096; // 4KB, matches typical OS page size

    private final int pageId;
    private final byte[] data;
    private boolean dirty; // true if modified since last flush to disk

    public Page(int pageId) {
        this.pageId = pageId;
        this.data = new byte[PAGE_SIZE];
        this.dirty = false;
    }

    public Page(int pageId, byte[] data) {
        if (data.length != PAGE_SIZE) {
            throw new IllegalArgumentException(
                "Page data must be exactly " + PAGE_SIZE + " bytes, got " + data.length);
        }
        this.pageId = pageId;
        this.data = data;
        this.dirty = false;
    }

    public int getPageId() {
        return pageId;
    }

    public byte[] getData() {
        return data;
    }

    public boolean isDirty() {
        return dirty;
    }

    public void markDirty() {
        this.dirty = true;
    }

    public void clearDirty() {
        this.dirty = false;
    }

    /** Overwrite this page's bytes (e.g. after reading fresh data from disk). */
    public void setData(byte[] newData) {
        if (newData.length != PAGE_SIZE) {
            throw new IllegalArgumentException(
                "Page data must be exactly " + PAGE_SIZE + " bytes, got " + newData.length);
        }
        System.arraycopy(newData, 0, this.data, 0, PAGE_SIZE);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof Page)) return false;
        Page other = (Page) o;
        return pageId == other.pageId && Arrays.equals(data, other.data);
    }

    @Override
    public int hashCode() {
        return pageId;
    }
}