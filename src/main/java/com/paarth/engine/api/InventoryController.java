
package com.paarth.engine.api;

import org.springframework.web.bind.annotation.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

@RestController
@RequestMapping("/api/products")
@CrossOrigin
public class InventoryController {

    private final Map<Integer, Product> products = new LinkedHashMap<>();
    private final AtomicInteger ids = new AtomicInteger(1);

    public InventoryController() {
        add("Organic Bananas", "Fruits", 245, 100, 2.99, "Fresh Farms Co.");
        add("Fresh Milk", "Dairy", 156, 150, 3.99, "Dairy Best");
        add("Wheat Bread", "Bakery", 0, 50, 2.49, "Golden Bakery");
        add("Range Eggs", "Dairy", 89, 100, 5.99, "Sunny Farm");
        add("Cherry Tomatoes", "Vegetables", 178, 80, 4.99, "Green Valley");
        add("Chicken Breast", "Meat", 124, 100, 8.99, "Premium Meats");
        add("Greek Yogurt", "Dairy", 0, 60, 4.49, "Dairy Best");
    }

    private void add(String name, String category, int quantity,
                     int minStock, double price, String supplier) {
        int id = ids.getAndIncrement();
        products.put(id, new Product(id, name, category, quantity,
                minStock, price, supplier));
    }

    @GetMapping
    public synchronized Collection<Product> getAll() {
        return new ArrayList<>(products.values());
    }

    @PostMapping
    public synchronized Product create(@RequestBody Product p) {
        int id = ids.getAndIncrement();
        p.id = id;
        products.put(id, p);
        return p;
    }

    @PutMapping("/{id}")
    public synchronized Product update(@PathVariable int id,
                                         @RequestBody Product p) {
        if (!products.containsKey(id)) {
            throw new NoSuchElementException("Product not found");
        }
        p.id = id;
        products.put(id, p);
        return p;
    }

    @DeleteMapping("/{id}")
    public synchronized void delete(@PathVariable int id) {
        products.remove(id);
    }

    @PatchMapping("/{id}/stock")
    public synchronized Product updateStock(@PathVariable int id,
            @RequestParam int change) {
        Product p = products.get(id);
        if (p == null) throw new NoSuchElementException("Product not found");
        if (p.quantity + change < 0)
            throw new IllegalArgumentException("Insufficient stock");
        p.quantity += change;
        return p;
    }

    public static class Product {
        public int id;
        public String name;
        public String category;
        public int quantity;
        public int minStock;
        public double price;
        public String supplier;

        public Product() {}

        public Product(int id, String name, String category, int quantity,
                       int minStock, double price, String supplier) {
            this.id = id;
            this.name = name;
            this.category = category;
            this.quantity = quantity;
            this.minStock = minStock;
            this.price = price;
            this.supplier = supplier;
        }
    }
}
