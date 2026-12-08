
package com.paarth.engine;

import com.paarth.engine.storage.DiskManager;
import com.paarth.engine.storage.Page;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

public class Main {

    public static void main(String[] args) {

        String dbPath = "inventory.db";

        try (DiskManager disk = new DiskManager(dbPath)) {

            System.out.println("================================");
            System.out.println("  INVENTORY STORAGE ENGINE");
            System.out.println("================================");

            // 1. Allocate page
            int pageId = disk.allocatePage();
            System.out.println("Page allocated: " + pageId);

            // 2. Create page and write data
            Page page = new Page(pageId);

            String message = "Hello! Inventory Engine is working.";
            byte[] data = message.getBytes(StandardCharsets.UTF_8);

            System.arraycopy(data, 0, page.getData(), 0, data.length);
            page.markDirty();

            System.out.println("Page created: " + page.getPageId());
            System.out.println("Page size: " + Page.PAGE_SIZE + " bytes");

            // 3. Write page to disk
            disk.writePage(page);
            System.out.println("Data written to disk successfully!");

            // 4. Read page from disk
            Page readPage = disk.readPage(pageId);

            byte[] readData = Arrays.copyOf(
                readPage.getData(), data.length
            );

            String result = new String(
                readData, StandardCharsets.UTF_8
            );

            System.out.println("Data read: " + result);

            // 5. Verify
            System.out.println(
                "Verification: " +
                (message.equals(result) ? "PASSED" : "FAILED")
            );

            System.out.println("Database pages: "
                + disk.getFileSizeInPages());

            System.out.println("================================");
            System.out.println("  ENGINE EXECUTION COMPLETED");
            System.out.println("================================");

        } catch (Exception e) {
            e.printStackTrace();
        }
    }
}
