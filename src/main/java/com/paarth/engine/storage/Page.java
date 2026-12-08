
package com.paarth.engine.storage;

import java.util.Arrays;

public class Page {

    public static final int PAGE_SIZE = 4096;

    private final int pageId;
    private final byte[] data;
    private boolean dirty;

    public Page(int pageId) {
        if (pageId < 0) {
            throw new IllegalArgumentException("Page ID cannot be negative");
        }

        this.pageId = pageId;
        this.data = new byte[PAGE_SIZE];
        this.dirty = false;
    }

    public Page(int pageId, byte[] data) {
        if (pageId < 0) {
            throw new IllegalArgumentException("Page ID cannot be negative");
        }

        if (data == null || data.length != PAGE_SIZE) {
            throw new IllegalArgumentException(
                "Page data must be exactly " + PAGE_SIZE + " bytes"
            );
        }

        this.pageId = pageId;
        this.data = Arrays.copyOf(data, PAGE_SIZE);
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

    public void setData(byte[] newData) {
        if (newData == null || newData.length != PAGE_SIZE) {
            throw new IllegalArgumentException(
                "Page data must be exactly " + PAGE_SIZE + " bytes"
            );
        }

        System.arraycopy(newData, 0, this.data, 0, PAGE_SIZE);
        this.dirty = true;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof Page)) return false;

        Page other = (Page) o;

        return pageId == other.pageId
            && Arrays.equals(data, other.data);
    }

    @Override
    public int hashCode() {
        return 31 * pageId + Arrays.hashCode(data);
    }
}
