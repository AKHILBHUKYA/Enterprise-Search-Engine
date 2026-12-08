package com.paarth.engine;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.paarth.engine.api.InventoryController;
import com.paarth.engine.storage.DiskManager;
import com.paarth.engine.storage.Page;
import com.paarth.engine.wal.LogRecord;
import com.paarth.engine.wal.WriteAheadLog;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.filter.OncePerRequestFilter;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

/**
 * Enterprise backend module for authentication, user profiles, suppliers,
 * customers, purchase orders, audit logs, settings, and demo reset.
 *
 * Persists all enterprise entities durably through the custom storage engine
 * (DiskManager + Page + WriteAheadLog) using WAL-first page writes and
 * crash recovery, and exposes REST endpoints via Spring MVC without starting
 * a conflicting secondary HTTP server.
 */
public class EnterpriseBackend {

    private EnterpriseBackend() {}

    // =====================================================================
    // STORAGE PORT & REAL DISK/WAL ENGINE ADAPTER
    // =====================================================================
    public interface StoragePort {
        long append(String entity, String json);
        List<String> readAll(String entity);
        boolean delete(String entity, long id);
        boolean update(String entity, long id, String json);
        void recover();
    }

    /**
     * Durable slotted-page + WAL adapter backed by DiskManager, Page, and WriteAheadLog.
     *
     * Page layout (4096 bytes):
     *   [0..3]   int magic = 0x50414152 ("PAAR")
     *   [4..7]   int payloadLength (0 = empty/tombstoned slot)
     *   [8..]    UTF-8 envelope JSON: {"entity":"...","id":123,"deleted":false,"payload":"..."}
     *
     * Every write logs beforeImage and afterImage to WriteAheadLog (which fsyncs)
     * BEFORE writing the Page via DiskManager (which also fsyncs).
     */
    public static class EngineStorageAdapter implements StoragePort, AutoCloseable {
        private static final int PAGE_MAGIC = 0x50414152;
        private static final int HEADER_BYTES = 8;
        private static final int MAX_PAYLOAD_BYTES = Page.PAGE_SIZE - HEADER_BYTES;

        private final DiskManager diskManager;
        private final WriteAheadLog wal;
        private final ObjectMapper mapper;
        private final AtomicLong txnCounter = new AtomicLong(1);

        // entity -> (recordId -> SlotLocation)
        private final Map<String, NavigableMap<Long, SlotLocation>> index = new ConcurrentHashMap<>();
        // entity -> max observed ID
        private final Map<String, Long> maxIds = new ConcurrentHashMap<>();
        // Free/tombstoned page IDs available for reuse
        private final Deque<Integer> freePages = new ArrayDeque<>();
        private boolean recovered = false;

        private static final class SlotLocation {
            final int pageId;
            String payloadJson;

            SlotLocation(int pageId, String payloadJson) {
                this.pageId = pageId;
                this.payloadJson = payloadJson;
            }
        }

        public static final class PageEnvelope {
            public String entity;
            public long id;
            public boolean deleted;
            public String payload;

            public PageEnvelope() {}

            public PageEnvelope(String entity, long id, boolean deleted, String payload) {
                this.entity = entity;
                this.id = id;
                this.deleted = deleted;
                this.payload = payload;
            }
        }

        public EngineStorageAdapter(DiskManager diskManager, WriteAheadLog wal, ObjectMapper mapper) {
            this.diskManager = Objects.requireNonNull(diskManager);
            this.wal = Objects.requireNonNull(wal);
            this.mapper = Objects.requireNonNull(mapper);
        }

        @Override
        public synchronized void recover() {
            if (recovered) return;
            index.clear();
            maxIds.clear();
            freePages.clear();

            try {
                // 1. Replay WAL records into DiskManager pages (redo) so any crash
                //    between WAL fsync and DiskManager page write is healed.
                List<LogRecord> walRecords = readWalSafely();
                long maxTxn = 0;
                for (LogRecord rec : walRecords) {
                    maxTxn = Math.max(maxTxn, rec.getTxnId());
                    byte[] after = rec.getAfterImage();
                    if (after != null && after.length == Page.PAGE_SIZE) {
                        Page page = new Page(rec.getPageId(), Arrays.copyOf(after, Page.PAGE_SIZE));
                        while (diskManager.getFileSizeInPages() <= rec.getPageId()) {
                            int allocated = diskManager.allocatePage();
                            if (allocated < rec.getPageId()) {
                                diskManager.writePage(new Page(allocated));
                            }
                        }
                        diskManager.writePage(page);
                    }
                }
                txnCounter.set(maxTxn + 1);

                // 2. Scan all pages on disk to rebuild in-memory slot index
                long pageCount = diskManager.getFileSizeInPages();
                for (int pageId = 0; pageId < pageCount; pageId++) {
                    Page page = diskManager.readPage(pageId);
                    PageEnvelope env = decodePage(page);
                    if (env == null || env.entity == null) {
                        freePages.addLast(pageId);
                        continue;
                    }
                    maxIds.merge(env.entity, env.id, Math::max);
                    if (env.deleted || env.payload == null) {
                        freePages.addLast(pageId);
                    } else {
                        index.computeIfAbsent(env.entity, k -> new TreeMap<>())
                                .put(env.id, new SlotLocation(pageId, env.payload));
                    }
                }
                recovered = true;
            } catch (IOException e) {
                throw new IllegalStateException("Storage recovery failed", e);
            }
        }

        private List<LogRecord> readWalSafely() {
            try {
                return wal.readAll();
            } catch (Exception e) {
                // If trailing WAL record was truncated/corrupted on hard power loss,
                // return empty/partial recovery safely without crashing startup.
                return List.of();
            }
        }

        @Override
        public synchronized long append(String entity, String json) {
            if (!recovered) recover();
            long nextId = maxIds.getOrDefault(entity, 0L) + 1L;
            maxIds.put(entity, nextId);

            int pageId = freePages.isEmpty() ? diskManager.allocatePage() : freePages.removeFirst();
            byte[] beforeImage = readExistingPageBytes(pageId);
            byte[] afterImage = encodePage(new PageEnvelope(entity, nextId, false, json));

            writeWalThenPage(pageId, beforeImage, afterImage);
            index.computeIfAbsent(entity, k -> new TreeMap<>())
                    .put(nextId, new SlotLocation(pageId, json));
            return nextId;
        }

        @Override
        public synchronized List<String> readAll(String entity) {
            if (!recovered) recover();
            NavigableMap<Long, SlotLocation> map = index.get(entity);
            if (map == null || map.isEmpty()) return List.of();
            List<String> out = new ArrayList<>(map.size());
            for (SlotLocation loc : map.values()) {
                out.add(loc.payloadJson);
            }
            return out;
        }

        @Override
        public synchronized boolean update(String entity, long id, String json) {
            if (!recovered) recover();
            NavigableMap<Long, SlotLocation> map = index.get(entity);
            if (map == null) return false;
            SlotLocation loc = map.get(id);
            if (loc == null) return false;

            byte[] beforeImage = readExistingPageBytes(loc.pageId);
            byte[] afterImage = encodePage(new PageEnvelope(entity, id, false, json));

            writeWalThenPage(loc.pageId, beforeImage, afterImage);
            loc.payloadJson = json;
            return true;
        }

        @Override
        public synchronized boolean delete(String entity, long id) {
            if (!recovered) recover();
            NavigableMap<Long, SlotLocation> map = index.get(entity);
            if (map == null) return false;
            SlotLocation loc = map.remove(id);
            if (loc == null) return false;

            byte[] beforeImage = readExistingPageBytes(loc.pageId);
            byte[] afterImage = encodePage(new PageEnvelope(entity, id, true, null));

            writeWalThenPage(loc.pageId, beforeImage, afterImage);
            freePages.addLast(loc.pageId);
            return true;
        }

        private void writeWalThenPage(int pageId, byte[] beforeImage, byte[] afterImage) {
            try {
                long txnId = txnCounter.getAndIncrement();
                wal.append(txnId, pageId, beforeImage, afterImage);
                Page page = new Page(pageId, afterImage);
                page.markDirty();
                diskManager.writePage(page);
            } catch (IOException e) {
                throw new IllegalStateException("Durable write failed for page " + pageId, e);
            }
        }

        private byte[] readExistingPageBytes(int pageId) {
            try {
                if (pageId < diskManager.getFileSizeInPages()) {
                    return Arrays.copyOf(diskManager.readPage(pageId).getData(), Page.PAGE_SIZE);
                }
            } catch (IOException ignored) {
            }
            return new byte[Page.PAGE_SIZE];
        }

        private byte[] encodePage(PageEnvelope envelope) {
            try {
                byte[] jsonBytes = mapper.writeValueAsString(envelope).getBytes(StandardCharsets.UTF_8);
                if (jsonBytes.length > MAX_PAYLOAD_BYTES) {
                    throw new IllegalArgumentException(
                            "Record exceeds single 4KB page capacity (" + jsonBytes.length + " > " + MAX_PAYLOAD_BYTES + ")");
                }
                ByteBuffer buf = ByteBuffer.allocate(Page.PAGE_SIZE);
                buf.putInt(PAGE_MAGIC);
                buf.putInt(jsonBytes.length);
                buf.put(jsonBytes);
                return buf.array();
            } catch (JsonProcessingException e) {
                throw new IllegalStateException("Failed to serialize page envelope", e);
            }
        }

        private PageEnvelope decodePage(Page page) {
            ByteBuffer buf = ByteBuffer.wrap(page.getData());
            int magic = buf.getInt();
            if (magic != PAGE_MAGIC) return null;
            int len = buf.getInt();
            if (len <= 0 || len > MAX_PAYLOAD_BYTES) return null;
            byte[] jsonBytes = new byte[len];
            buf.get(jsonBytes);
            try {
                return mapper.readValue(new String(jsonBytes, StandardCharsets.UTF_8), PageEnvelope.class);
            } catch (Exception e) {
                return null;
            }
        }

        @Override
        public void close() throws IOException {
            wal.close();
            diskManager.close();
        }
    }

    // =====================================================================
    // MODELS
    // =====================================================================
    public static class UserAccount {
        public long id;
        public String username;
        @JsonIgnore
        public String passwordHash;
        @JsonProperty("passwordHash")
        public String storedPasswordHash;
        public String fullName;
        public String email;
        public String phone;
        public String role;         // ADMIN, MANAGER, VIEWER, USER
        public String avatarUrl;
        public boolean active = true;
    }

    public static class Supplier {
        public long id;
        public String companyName;
        public String contactPerson;
        public String email;
        public String phone;
        public int leadTimeDays;
        public String createdAt;
    }

    public static class Customer {
        public long id;
        public String name;
        public String email;
        public String phone;
        public String address;
        public String createdAt;
    }

    public static class PurchaseOrder {
        public static final String PENDING = "PENDING";
        public static final String RECEIVED = "RECEIVED";
        public static final String CANCELLED = "CANCELLED";

        public long id;
        public String supplierName;
        public List<Line> lines = new ArrayList<>();
        public double total;
        public String status;
        public String createdAt;
        public String completedAt;

        public static class Line {
            public long productId;
            public String sku;
            public int quantity;
            public double unitCost;
        }
    }

    public static class AuditLog {
        public long id;
        public String timestamp;
        public String user;
        public String entityType;
        public String entityId;
        public String action;
        public String previousValue;
        public String newValue;
        public Integer quantityChange;
        public String description;
    }

    public static class AppSettings {
        public String theme = "light";
        public boolean notificationsEnabled = true;
        public String tableDensity = "comfortable";
        public int lowStockThreshold = 10;
        public String currency = "USD";
        public String costingMethod = "FIFO";
    }

    // =====================================================================
    // DTOs
    // =====================================================================
    public static class LoginRequest {
        public String username;
        public String password;
    }

    public static class RegisterRequest {
        public String username;
        public String password;
        public String fullName;
        public String email;
        public String phone;
        public String role;
    }

    public static class ProfileUpdateRequest {
        public String fullName;
        public String email;
        public String phone;
        public String avatarUrl;
    }

    public static class PasswordChangeRequest {
        public String currentPassword;
        public String newPassword;
    }

    public static class SupplierRequest {
        public String companyName;
        public String contactPerson;
        public String email;
        public String phone;
        public Integer leadTimeDays;
    }

    public static class CustomerRequest {
        public String name;
        public String email;
        public String phone;
        public String address;
    }

    public static class PoCreateRequest {
        public String supplierName;
        public List<LineReq> lines;

        public static class LineReq {
            public Long productId;
            public Integer quantity;
            public Double unitCost;
        }
    }

    public static class ResetRequest {
        public Boolean confirm;
    }

    // =====================================================================
    // REPOSITORY LAYER
    // =====================================================================
    public static abstract class JsonRepository<T> {
        protected final StoragePort storage;
        protected final ObjectMapper mapper;
        protected final String entity;
        protected final AtomicLong idCounter = new AtomicLong(0);
        protected final Map<Long, T> cache = new ConcurrentHashMap<>();

        protected JsonRepository(StoragePort storage, ObjectMapper mapper, String entity) {
            this.storage = storage;
            this.mapper = mapper;
            this.entity = entity;
        }

        public synchronized void load() {
            storage.recover();
            cache.clear();
            long max = 0;
            for (String raw : storage.readAll(entity)) {
                try {
                    T item = mapper.readValue(raw, getEntityClass());
                    long id = extractId(item);
                    cache.put(id, item);
                    max = Math.max(max, id);
                } catch (Exception ignored) {
                }
            }
            idCounter.set(max);
        }

        public List<T> all() {
            return cache.values().stream()
                    .sorted(Comparator.comparingLong(this::extractId))
                    .collect(Collectors.toList());
        }

        public Optional<T> find(long id) {
            return Optional.ofNullable(cache.get(id));
        }

        public synchronized T insert(T item) {
            long id = idCounter.incrementAndGet();
            setId(item, id);
            storage.append(entity, toJson(item));
            cache.put(id, item);
            return item;
        }

        public synchronized boolean update(long id, T item) {
            if (!cache.containsKey(id)) return false;
            setId(item, id);
            if (!storage.update(entity, id, toJson(item))) return false;
            cache.put(id, item);
            return true;
        }

        public synchronized boolean delete(long id) {
            if (!cache.containsKey(id)) return false;
            if (!storage.delete(entity, id)) return false;
            cache.remove(id);
            return true;
        }

        public synchronized void clearAll() {
            for (Long id : new ArrayList<>(cache.keySet())) {
                storage.delete(entity, id);
            }
            cache.clear();
            idCounter.set(0);
        }

        protected String toJson(T item) {
            try {
                return mapper.writeValueAsString(item);
            } catch (JsonProcessingException e) {
                throw new IllegalStateException("Serialization failure", e);
            }
        }

        protected abstract Class<T> getEntityClass();
        protected abstract long extractId(T item);
        protected abstract void setId(T item, long id);
    }

    public static class UserRepository extends JsonRepository<UserAccount> {
        public UserRepository(StoragePort s, ObjectMapper m) { super(s, m, "users"); }

        public Optional<UserAccount> byUsername(String username) {
            if (username == null) return Optional.empty();
            return cache.values().stream()
                    .filter(u -> u.username != null && u.username.equalsIgnoreCase(username.trim()))
                    .findFirst();
        }

        @Override protected Class<UserAccount> getEntityClass() { return UserAccount.class; }
        @Override protected long extractId(UserAccount item) { return item.id; }
        @Override protected void setId(UserAccount item, long id) { item.id = id; }
    }

    public static class SupplierRepository extends JsonRepository<Supplier> {
        public SupplierRepository(StoragePort s, ObjectMapper m) { super(s, m, "suppliers"); }

        public boolean existsByName(String name) {
            if (name == null) return false;
            return cache.values().stream()
                    .anyMatch(s -> s.companyName != null && s.companyName.equalsIgnoreCase(name.trim()));
        }

        public boolean existsByNameExcludingId(String name, long excludeId) {
            if (name == null) return false;
            return cache.values().stream()
                    .anyMatch(s -> s.id != excludeId && s.companyName != null
                            && s.companyName.equalsIgnoreCase(name.trim()));
        }

        @Override protected Class<Supplier> getEntityClass() { return Supplier.class; }
        @Override protected long extractId(Supplier item) { return item.id; }
        @Override protected void setId(Supplier item, long id) { item.id = id; }
    }

    public static class CustomerRepository extends JsonRepository<Customer> {
        public CustomerRepository(StoragePort s, ObjectMapper m) { super(s, m, "customers"); }

        public boolean existsByName(String name) {
            if (name == null) return false;
            return cache.values().stream()
                    .anyMatch(c -> c.name != null && c.name.equalsIgnoreCase(name.trim()));
        }

        public boolean existsByNameExcludingId(String name, long excludeId) {
            if (name == null) return false;
            return cache.values().stream()
                    .anyMatch(c -> c.id != excludeId && c.name != null
                            && c.name.equalsIgnoreCase(name.trim()));
        }

        @Override protected Class<Customer> getEntityClass() { return Customer.class; }
        @Override protected long extractId(Customer item) { return item.id; }
        @Override protected void setId(Customer item, long id) { item.id = id; }
    }

    public static class PurchaseOrderRepository extends JsonRepository<PurchaseOrder> {
        public PurchaseOrderRepository(StoragePort s, ObjectMapper m) { super(s, m, "purchase_orders"); }
        @Override protected Class<PurchaseOrder> getEntityClass() { return PurchaseOrder.class; }
        @Override protected long extractId(PurchaseOrder item) { return item.id; }
        @Override protected void setId(PurchaseOrder item, long id) { item.id = id; }
    }

    public static class AuditRepository extends JsonRepository<AuditLog> {
        public AuditRepository(StoragePort s, ObjectMapper m) { super(s, m, "audit_logs"); }

        public synchronized AuditLog record(String user, String entityType, String entityId, String action,
                                            String prev, String next, Integer qtyChange, String desc) {
            AuditLog log = new AuditLog();
            log.timestamp = Instant.now().toString();
            log.user = user == null ? "system" : user;
            log.entityType = entityType;
            log.entityId = entityId;
            log.action = action;
            log.previousValue = prev;
            log.newValue = next;
            log.quantityChange = qtyChange;
            log.description = desc;
            return insert(log);
        }

        @Override protected Class<AuditLog> getEntityClass() { return AuditLog.class; }
        @Override protected long extractId(AuditLog item) { return item.id; }
        @Override protected void setId(AuditLog item, long id) { item.id = id; }
    }

    public static class SettingsRepository {
        private final StoragePort storage;
        private final ObjectMapper mapper;
        private static final String ENTITY = "settings";
        private static final long FIXED_ID = 1L;
        private volatile AppSettings cached = new AppSettings();

        public SettingsRepository(StoragePort s, ObjectMapper m) {
            this.storage = s;
            this.mapper = m;
        }

        public synchronized void load() {
            storage.recover();
            List<String> existing = storage.readAll(ENTITY);
            if (existing.isEmpty()) {
                storage.append(ENTITY, toJson(cached));
                return;
            }
            for (String raw : existing) {
                try {
                    AppSettings loaded = mapper.readValue(raw, AppSettings.class);
                    if (loaded != null) {
                        this.cached = loaded;
                        return;
                    }
                } catch (Exception ignored) {
                }
            }
            storage.append(ENTITY, toJson(cached));
        }

        public AppSettings get() {
            return cached;
        }

        public synchronized AppSettings save(AppSettings settings) {
            if (!storage.update(ENTITY, FIXED_ID, toJson(settings))) {
                storage.append(ENTITY, toJson(settings));
            }
            this.cached = settings;
            return settings;
        }

        private String toJson(AppSettings s) {
            try {
                return mapper.writeValueAsString(s);
            } catch (JsonProcessingException e) {
                throw new IllegalStateException("Failed to serialize settings", e);
            }
        }
    }

    // =====================================================================
    // SECURITY & AUTH SERVICE (PBKDF2-HMAC-SHA256 + HMAC-SHA256 SIGNED TOKENS)
    // =====================================================================
    public static class PasswordHasher {
        private static final int ITERATIONS = 120_000;
        private static final int KEY_LENGTH = 256;
        private final SecureRandom random = new SecureRandom();

        public String hash(String rawPassword) {
            if (rawPassword == null || rawPassword.isEmpty()) {
                throw new IllegalArgumentException("Password cannot be empty");
            }
            byte[] salt = new byte[16];
            random.nextBytes(salt);
            byte[] derived = pbkdf2(rawPassword.toCharArray(), salt, ITERATIONS, KEY_LENGTH);
            return "pbkdf2$" + ITERATIONS + "$"
                    + Base64.getEncoder().encodeToString(salt) + "$"
                    + Base64.getEncoder().encodeToString(derived);
        }

        public boolean matches(String rawPassword, String encoded) {
            if (rawPassword == null || encoded == null) return false;
            String[] parts = encoded.split("\\$");
            if (parts.length != 4 || !"pbkdf2".equals(parts[0])) return false;
            try {
                int iterations = Integer.parseInt(parts[1]);
                byte[] salt = Base64.getDecoder().decode(parts[2]);
                byte[] expected = Base64.getDecoder().decode(parts[3]);
                byte[] actual = pbkdf2(rawPassword.toCharArray(), salt, iterations, expected.length * 8);
                return MessageDigest.isEqual(expected, actual);
            } catch (Exception e) {
                return false;
            }
        }

        private byte[] pbkdf2(char[] password, byte[] salt, int iterations, int keyLengthBits) {
            try {
                javax.crypto.SecretKeyFactory skf = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
                javax.crypto.spec.PBEKeySpec spec = new javax.crypto.spec.PBEKeySpec(password, salt, iterations, keyLengthBits);
                return skf.generateSecret(spec).getEncoded();
            } catch (Exception e) {
                throw new IllegalStateException("Password hashing failed", e);
            }
        }
    }

    public static class AuthService {
        private static final long TOKEN_TTL_SECONDS = 12 * 3600L;
        private static final Set<String> VALID_ROLES = Set.of("ADMIN", "MANAGER", "VIEWER", "USER");

        private final UserRepository users;
        private final PasswordHasher hasher;
        private final byte[] hmacSecret;
        private final Set<String> revokedTokens = ConcurrentHashMap.newKeySet();

        public AuthService(UserRepository users, PasswordHasher hasher, String secretSeed) {
            this.users = users;
            this.hasher = hasher;
            String seed = (secretSeed != null && !secretSeed.isBlank())
                    ? secretSeed
                    : UUID.randomUUID().toString() + ":" + System.nanoTime();
            this.hmacSecret = sha256(seed.getBytes(StandardCharsets.UTF_8));
        }

        public UserAccount register(RegisterRequest req) {
            if (req == null || req.username == null || req.username.isBlank()) {
                throw new IllegalArgumentException("Username is required");
            }
            if (req.password == null || req.password.length() < 6) {
                throw new IllegalArgumentException("Password must be at least 6 characters");
            }
            String username = req.username.trim();
            if (users.byUsername(username).isPresent()) {
                throw new IllegalArgumentException("Username already exists: " + username);
            }
            String role = (req.role == null || req.role.isBlank()) ? "USER" : req.role.trim().toUpperCase();
            if (!VALID_ROLES.contains(role)) {
                throw new IllegalArgumentException("Invalid role: " + role);
            }
            UserAccount account = new UserAccount();
            account.username = username;
            account.storedPasswordHash = hasher.hash(req.password);
            account.fullName = req.fullName == null ? username : req.fullName.trim();
            account.email = req.email == null ? username + "@localhost" : req.email.trim();
            account.phone = req.phone;
            account.role = role;
            account.active = true;
            return users.insert(account);
        }

        public Optional<UserAccount> authenticate(String username, String rawPassword) {
            if (username == null || rawPassword == null) return Optional.empty();
            return users.byUsername(username)
                    .filter(u -> u.active && hasher.matches(rawPassword, u.storedPasswordHash));
        }

        public String issueToken(UserAccount user) {
            long exp = Instant.now().getEpochSecond() + TOKEN_TTL_SECONDS;
            String nonce = UUID.randomUUID().toString();
            String payload = user.id + ":" + user.username + ":" + exp + ":" + nonce;
            String encodedPayload = Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(payload.getBytes(StandardCharsets.UTF_8));
            String signature = sign(encodedPayload);
            return encodedPayload + "." + signature;
        }

        public Optional<UserAccount> resolveToken(String token) {
            if (token == null || token.isBlank() || revokedTokens.contains(token)) {
                return Optional.empty();
            }
            String[] parts = token.split("\\.");
            if (parts.length != 2) return Optional.empty();
            String expectedSig = sign(parts[0]);
            if (!MessageDigest.isEqual(
                    expectedSig.getBytes(StandardCharsets.UTF_8),
                    parts[1].getBytes(StandardCharsets.UTF_8))) {
                return Optional.empty();
            }
            try {
                String decoded = new String(Base64.getUrlDecoder().decode(parts[0]), StandardCharsets.UTF_8);
                String[] claims = decoded.split(":");
                if (claims.length < 4) return Optional.empty();
                long userId = Long.parseLong(claims[0]);
                long exp = Long.parseLong(claims[2]);
                if (Instant.now().getEpochSecond() > exp) {
                    return Optional.empty();
                }
                return users.find(userId).filter(u -> u.active);
            } catch (Exception e) {
                return Optional.empty();
            }
        }

        public void revoke(String token) {
            if (token != null && !token.isBlank()) {
                revokedTokens.add(token);
            }
        }

        public UserAccount updateProfile(long userId, ProfileUpdateRequest req) {
            UserAccount u = users.find(userId)
                    .orElseThrow(() -> new IllegalArgumentException("User not found"));
            if (req.fullName == null || req.fullName.isBlank()) {
                throw new IllegalArgumentException("fullName is required");
            }
            if (req.email == null || req.email.isBlank()) {
                throw new IllegalArgumentException("email is required");
            }
            u.fullName = req.fullName.trim();
            u.email = req.email.trim();
            u.phone = req.phone;
            u.avatarUrl = req.avatarUrl;
            users.update(userId, u);
            return u;
        }

        public void changePassword(long userId, PasswordChangeRequest req) {
            UserAccount u = users.find(userId)
                    .orElseThrow(() -> new IllegalArgumentException("User not found"));
            if (req == null || !hasher.matches(req.currentPassword, u.storedPasswordHash)) {
                throw new IllegalArgumentException("Current password is incorrect");
            }
            if (req.newPassword == null || req.newPassword.length() < 8) {
                throw new IllegalArgumentException("New password must be at least 8 characters");
            }
            u.storedPasswordHash = hasher.hash(req.newPassword);
            users.update(userId, u);
        }

        public UserAccount setUserActive(long targetUserId, boolean active) {
            UserAccount u = users.find(targetUserId)
                    .orElseThrow(() -> new IllegalArgumentException("User not found"));
            u.active = active;
            users.update(targetUserId, u);
            return u;
        }

        public List<Map<String, Object>> listUsersSanitized() {
            return users.all().stream().map(AuthService::toSafeMap).collect(Collectors.toList());
        }

        public static Map<String, Object> toSafeMap(UserAccount u) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", u.id);
            m.put("username", u.username);
            m.put("fullName", u.fullName);
            m.put("email", u.email);
            m.put("phone", u.phone);
            m.put("role", u.role);
            m.put("avatarUrl", u.avatarUrl);
            m.put("active", u.active);
            return m;
        }

        private String sign(String data) {
            try {
                Mac mac = Mac.getInstance("HmacSHA256");
                mac.init(new SecretKeySpec(hmacSecret, "HmacSHA256"));
                byte[] sig = mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
                return Base64.getUrlEncoder().withoutPadding().encodeToString(sig);
            } catch (Exception e) {
                throw new IllegalStateException("Token signing failure", e);
            }
        }

        private static byte[] sha256(byte[] input) {
            try {
                return MessageDigest.getInstance("SHA-256").digest(input);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }

    // =====================================================================
    // PRODUCT BRIDGE (connects Purchase Orders to InventoryController)
    // =====================================================================
    public interface ProductPort {
        Optional<InventoryController.Product> findById(int id);
        void adjustStockTransactional(Map<Integer, Integer> deltas);
    }

    public static class InventoryControllerProductPort implements ProductPort {
        private final InventoryController inventoryController;
        private final SettingsRepository settings;

        public InventoryControllerProductPort(InventoryController inventoryController,
                                              SettingsRepository settings) {
            this.inventoryController = Objects.requireNonNull(inventoryController);
            this.settings = Objects.requireNonNull(settings);
        }

        @Override
        public Optional<InventoryController.Product> findById(int id) {
            return inventoryController.getAll().stream()
                    .filter(p -> p.id == id)
                    .findFirst();
        }

        @Override
        public synchronized void adjustStockTransactional(Map<Integer, Integer> deltas) {
            // Phase 1: Validate all products and resulting quantities before mutating anything
            Map<Integer, InventoryController.Product> existing = inventoryController.getAll().stream()
                    .collect(Collectors.toMap(p -> p.id, p -> p));

            for (Map.Entry<Integer, Integer> entry : deltas.entrySet()) {
                int productId = entry.getKey();
                int delta = entry.getValue();
                InventoryController.Product p = existing.get(productId);
                if (p == null) {
                    throw new IllegalArgumentException("Unknown product id: " + productId);
                }
                if (p.quantity + delta < 0) {
                    throw new IllegalStateException("Stock would go negative for product: " + p.name);
                }
            }

            // Phase 2: Apply updates
            int globalThreshold = settings.get().lowStockThreshold;
            for (Map.Entry<Integer, Integer> entry : deltas.entrySet()) {
                int productId = entry.getKey();
                int delta = entry.getValue();
                InventoryController.Product updated = inventoryController.updateStock(productId, delta);
                int effectiveThreshold = Math.max(globalThreshold, updated.minStock);
                if (updated.quantity <= effectiveThreshold) {
                    System.out.println("[ALERT] Low stock: " + updated.name
                            + " (id=" + updated.id + ") = " + updated.quantity
                            + " (threshold " + effectiveThreshold + ")");
                }
            }
        }
    }

    // =====================================================================
    // DOMAIN SERVICES
    // =====================================================================
    public static class SupplierService {
        private final SupplierRepository suppliers;
        private final PurchaseOrderRepository orders;
        private final AuditRepository audit;

        public SupplierService(SupplierRepository s, PurchaseOrderRepository p, AuditRepository a) {
            this.suppliers = s;
            this.orders = p;
            this.audit = a;
        }

        public List<Supplier> all() { return suppliers.all(); }
        public Optional<Supplier> byId(long id) { return suppliers.find(id); }

        public Supplier create(SupplierRequest req, String actor) {
            validate(req);
            if (suppliers.existsByName(req.companyName)) {
                throw new IllegalArgumentException("Duplicate supplier name: " + req.companyName.trim());
            }
            Supplier sup = new Supplier();
            sup.companyName = req.companyName.trim();
            sup.contactPerson = req.contactPerson == null ? null : req.contactPerson.trim();
            sup.email = req.email == null ? null : req.email.trim();
            sup.phone = req.phone == null ? null : req.phone.trim();
            sup.leadTimeDays = req.leadTimeDays == null ? 0 : req.leadTimeDays;
            sup.createdAt = Instant.now().toString();
            Supplier saved = suppliers.insert(sup);
            audit.record(actor, "SUPPLIER", String.valueOf(saved.id), "CREATE",
                    null, saved.companyName, null, "Supplier created");
            return saved;
        }

        public Optional<Supplier> update(long id, SupplierRequest req, String actor) {
            validate(req);
            Optional<Supplier> found = suppliers.find(id);
            if (found.isEmpty()) return Optional.empty();
            if (suppliers.existsByNameExcludingId(req.companyName, id)) {
                throw new IllegalArgumentException("Duplicate supplier name: " + req.companyName.trim());
            }
            Supplier existing = found.get();
            String prev = existing.companyName;
            existing.companyName = req.companyName.trim();
            existing.contactPerson = req.contactPerson == null ? null : req.contactPerson.trim();
            existing.email = req.email == null ? null : req.email.trim();
            existing.phone = req.phone == null ? null : req.phone.trim();
            if (req.leadTimeDays != null) existing.leadTimeDays = req.leadTimeDays;
            suppliers.update(id, existing);
            audit.record(actor, "SUPPLIER", String.valueOf(id), "UPDATE",
                    prev, existing.companyName, null, "Supplier updated");
            return Optional.of(existing);
        }

        public boolean delete(long id, String actor) {
            Supplier sup = suppliers.find(id).orElse(null);
            if (sup == null) return false;
            boolean hasPending = orders.all().stream()
                    .anyMatch(po -> PurchaseOrder.PENDING.equals(po.status)
                            && sup.companyName != null
                            && sup.companyName.equalsIgnoreCase(po.supplierName));
            if (hasPending) {
                throw new IllegalStateException("Supplier has pending purchase orders");
            }
            suppliers.delete(id);
            audit.record(actor, "SUPPLIER", String.valueOf(id), "DELETE",
                    sup.companyName, null, null, "Supplier deleted");
            return true;
        }

        private void validate(SupplierRequest req) {
            if (req == null || req.companyName == null || req.companyName.isBlank()) {
                throw new IllegalArgumentException("companyName is required");
            }
            if (req.email != null && !req.email.isBlank() && !req.email.matches("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")) {
                throw new IllegalArgumentException("Invalid email format");
            }
            if (req.leadTimeDays != null && (req.leadTimeDays < 0 || req.leadTimeDays > 365)) {
                throw new IllegalArgumentException("leadTimeDays must be between 0 and 365");
            }
        }
    }

    public static class CustomerService {
        private final CustomerRepository customers;
        private final AuditRepository audit;

        public CustomerService(CustomerRepository c, AuditRepository a) {
            this.customers = c;
            this.audit = a;
        }

        public List<Customer> all() { return customers.all(); }
        public Optional<Customer> byId(long id) { return customers.find(id); }

        public Customer create(CustomerRequest req, String actor) {
            validate(req);
            if (customers.existsByName(req.name)) {
                throw new IllegalArgumentException("Duplicate customer name: " + req.name.trim());
            }
            Customer c = new Customer();
            c.name = req.name.trim();
            c.email = req.email == null ? null : req.email.trim();
            c.phone = req.phone == null ? null : req.phone.trim();
            c.address = req.address == null ? null : req.address.trim();
            c.createdAt = Instant.now().toString();
            Customer saved = customers.insert(c);
            audit.record(actor, "CUSTOMER", String.valueOf(saved.id), "CREATE",
                    null, saved.name, null, "Customer created");
            return saved;
        }

        public Optional<Customer> update(long id, CustomerRequest req, String actor) {
            validate(req);
            Optional<Customer> found = customers.find(id);
            if (found.isEmpty()) return Optional.empty();
            if (customers.existsByNameExcludingId(req.name, id)) {
                throw new IllegalArgumentException("Duplicate customer name: " + req.name.trim());
            }
            Customer existing = found.get();
            String prev = existing.name;
            existing.name = req.name.trim();
            existing.email = req.email == null ? null : req.email.trim();
            existing.phone = req.phone == null ? null : req.phone.trim();
            existing.address = req.address == null ? null : req.address.trim();
            customers.update(id, existing);
            audit.record(actor, "CUSTOMER", String.valueOf(id), "UPDATE",
                    prev, existing.name, null, "Customer updated");
            return Optional.of(existing);
        }

        public boolean delete(long id, String actor) {
            Customer c = customers.find(id).orElse(null);
            if (c == null) return false;
            customers.delete(id);
            audit.record(actor, "CUSTOMER", String.valueOf(id), "DELETE",
                    c.name, null, null, "Customer deleted");
            return true;
        }

        private void validate(CustomerRequest req) {
            if (req == null || req.name == null || req.name.isBlank()) {
                throw new IllegalArgumentException("name is required");
            }
            if (req.email != null && !req.email.isBlank() && !req.email.matches("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")) {
                throw new IllegalArgumentException("Invalid email format");
            }
        }
    }

    public static class PurchaseOrderService {
        private final PurchaseOrderRepository orders;
        private final SupplierRepository suppliers;
        private final ProductPort productPort;
        private final AuditRepository audit;

        public PurchaseOrderService(PurchaseOrderRepository o, SupplierRepository s,
                                    ProductPort p, AuditRepository a) {
            this.orders = o;
            this.suppliers = s;
            this.productPort = p;
            this.audit = a;
        }

        public List<PurchaseOrder> all() { return orders.all(); }
        public Optional<PurchaseOrder> byId(long id) { return orders.find(id); }

        public PurchaseOrder create(PoCreateRequest req, String actor) {
            if (req == null || req.supplierName == null || req.supplierName.isBlank()) {
                throw new IllegalArgumentException("supplierName is required");
            }
            if (req.lines == null || req.lines.isEmpty()) {
                throw new IllegalArgumentException("At least one purchase order line is required");
            }
            if (!suppliers.existsByName(req.supplierName)) {
                throw new IllegalArgumentException("Unknown supplier: " + req.supplierName);
            }

            PurchaseOrder po = new PurchaseOrder();
            po.supplierName = req.supplierName.trim();
            po.status = PurchaseOrder.PENDING;
            po.createdAt = Instant.now().toString();
            double total = 0.0;

            for (PoCreateRequest.LineReq lr : req.lines) {
                if (lr == null || lr.productId == null) {
                    throw new IllegalArgumentException("productId is required on each line");
                }
                if (lr.quantity == null || lr.quantity <= 0) {
                    throw new IllegalArgumentException("quantity must be greater than 0");
                }
                if (lr.unitCost == null || lr.unitCost < 0.0) {
                    throw new IllegalArgumentException("unitCost must be >= 0");
                }
                int pid = Math.toIntExact(lr.productId);
                InventoryController.Product product = productPort.findById(pid)
                        .orElseThrow(() -> new IllegalArgumentException("Unknown product id: " + pid));

                PurchaseOrder.Line line = new PurchaseOrder.Line();
                line.productId = pid;
                line.sku = product.name;
                line.quantity = lr.quantity;
                line.unitCost = lr.unitCost;
                po.lines.add(line);
                total += lr.quantity * lr.unitCost;
            }
            po.total = Math.round(total * 100.0) / 100.0;
            PurchaseOrder saved = orders.insert(po);
            audit.record(actor, "PURCHASE_ORDER", String.valueOf(saved.id), "CREATE",
                    null, saved.status, null,
                    "PO created for " + saved.supplierName + " total " + saved.total);
            return saved;
        }

        public PurchaseOrder receive(long id, String actor) {
            return transition(id, PurchaseOrder.RECEIVED, actor);
        }

        public PurchaseOrder cancel(long id, String actor) {
            return transition(id, PurchaseOrder.CANCELLED, actor);
        }

        private synchronized PurchaseOrder transition(long id, String target, String actor) {
            PurchaseOrder po = orders.find(id)
                    .orElseThrow(() -> new NoSuchElementException("Purchase order not found: " + id));

            if (!PurchaseOrder.PENDING.equals(po.status)) {
                throw new IllegalStateException("Purchase order already finalized with status: " + po.status);
            }

            int qtyDelta = 0;
            if (PurchaseOrder.RECEIVED.equals(target)) {
                Map<Integer, Integer> deltas = new LinkedHashMap<>();
                for (PurchaseOrder.Line line : po.lines) {
                    int pid = Math.toIntExact(line.productId);
                    deltas.merge(pid, line.quantity, Integer::sum);
                    qtyDelta += line.quantity;
                }
                productPort.adjustStockTransactional(deltas);
            }

            String prev = po.status;
            po.status = target;
            po.completedAt = Instant.now().toString();
            orders.update(id, po);

            audit.record(actor, "PURCHASE_ORDER", String.valueOf(id),
                    PurchaseOrder.RECEIVED.equals(target) ? "RECEIVE" : "CANCEL",
                    prev, target,
                    PurchaseOrder.RECEIVED.equals(target) ? qtyDelta : null,
                    "PO " + (PurchaseOrder.RECEIVED.equals(target) ? "received; stock incremented" : "cancelled"));
            return po;
        }
    }

    public static class SettingsService {
        private final SettingsRepository repo;
        private final AuditRepository audit;

        public SettingsService(SettingsRepository r, AuditRepository a) {
            this.repo = r;
            this.audit = a;
        }

        public AppSettings get() { return repo.get(); }

        public AppSettings update(AppSettings req, String actor) {
            if (req == null) throw new IllegalArgumentException("Settings payload is required");
            if (req.lowStockThreshold < 0) {
                throw new IllegalArgumentException("lowStockThreshold must be >= 0");
            }
            AppSettings prev = repo.get();
            AppSettings saved = repo.save(req);
            audit.record(actor, "SETTINGS", "1", "UPDATE",
                    "threshold=" + prev.lowStockThreshold,
                    "threshold=" + saved.lowStockThreshold,
                    null, "Global settings updated");
            return saved;
        }
    }

    public static class AuditService {
        private final AuditRepository repo;

        public AuditService(AuditRepository r) { this.repo = r; }

        public List<AuditLog> query(String entityType, String entityId, String user,
                                    Instant from, Instant to, int limit) {
            int boundedLimit = Math.min(1000, Math.max(1, limit));
            return repo.all().stream()
                    .filter(l -> entityType == null || entityType.isBlank() || entityType.equalsIgnoreCase(l.entityType))
                    .filter(l -> entityId == null || entityId.isBlank() || entityId.equals(l.entityId))
                    .filter(l -> user == null || user.isBlank() || user.equalsIgnoreCase(l.user))
                    .filter(l -> {
                        if (from == null && to == null) return true;
                        Instant ts = Instant.parse(l.timestamp);
                        return (from == null || !ts.isBefore(from)) && (to == null || !ts.isAfter(to));
                    })
                    .sorted(Comparator.comparing((AuditLog l) -> l.timestamp).reversed())
                    .limit(boundedLimit)
                    .collect(Collectors.toList());
        }
    }

    // =====================================================================
    // DATA SEEDING
    // =====================================================================
    public static class DataSeeder {
        public static void seed(UserRepository users,
                                SupplierRepository suppliers,
                                CustomerRepository customers,
                                SettingsRepository settings,
                                PasswordHasher hasher) {
            if (users.all().isEmpty()) {
                UserAccount admin = new UserAccount();
                admin.username = "admin";
                admin.storedPasswordHash = hasher.hash("admin123");
                admin.fullName = "Administrator";
                admin.email = "admin@localhost";
                admin.role = "ADMIN";
                admin.active = true;
                users.insert(admin);

                UserAccount manager = new UserAccount();
                manager.username = "manager";
                manager.storedPasswordHash = hasher.hash("manager123");
                manager.fullName = "Operations Manager";
                manager.email = "manager@localhost";
                manager.role = "MANAGER";
                manager.active = true;
                users.insert(manager);

                UserAccount viewer = new UserAccount();
                viewer.username = "viewer";
                viewer.storedPasswordHash = hasher.hash("viewer123");
                viewer.fullName = "Inventory Viewer";
                viewer.email = "viewer@localhost";
                viewer.role = "VIEWER";
                viewer.active = true;
                users.insert(viewer);
            }

            if (suppliers.all().isEmpty()) {
                for (String[] row : new String[][]{
                        {"Fresh Farms Co.", "Anita Rao", "orders@freshfarms.example", "+1-555-0101"},
                        {"Dairy Best", "Vikram Menon", "supply@dairybest.example", "+1-555-0102"},
                        {"Golden Bakery", "Meera Nair", "sales@goldenbakery.example", "+1-555-0103"}
                }) {
                    Supplier s = new Supplier();
                    s.companyName = row[0];
                    s.contactPerson = row[1];
                    s.email = row[2];
                    s.phone = row[3];
                    s.leadTimeDays = 3;
                    s.createdAt = Instant.now().toString();
                    suppliers.insert(s);
                }
            }

            if (customers.all().isEmpty()) {
                for (String[] row : new String[][]{
                        {"Metro Grocers", "purchasing@metrogrocers.example", "+1-555-0201", "100 Market St"},
                        {"GreenLeaf Mart", "orders@greenleaf.example", "+1-555-0202", "42 Orchard Ave"}
                }) {
                    Customer c = new Customer();
                    c.name = row[0];
                    c.email = row[1];
                    c.phone = row[2];
                    c.address = row[3];
                    c.createdAt = Instant.now().toString();
                    customers.insert(c);
                }
            }

            settings.load();
        }
    }

    // =====================================================================
    // SPRING BOOT CONFIGURATION, SECURITY FILTER & CONTROLLERS
    // =====================================================================
    @Configuration
    public static class EnterpriseConfiguration {
        private EngineStorageAdapter storageAdapter;

        @Bean
        public ObjectMapper enterpriseObjectMapper() {
            return new ObjectMapper().findAndRegisterModules();
        }

        @Bean
        public PasswordHasher passwordHasher() {
            return new PasswordHasher();
        }

        @Bean
        public EngineStorageAdapter enterpriseStorageAdapter(
                ObjectMapper mapper,
                @Value("${enterprise.storage.db-path:enterprise.db}") String dbPath,
                @Value("${enterprise.storage.wal-path:enterprise.wal}") String walPath) throws IOException {
            DiskManager dm = new DiskManager(dbPath);
            WriteAheadLog wal = new WriteAheadLog(walPath);
            this.storageAdapter = new EngineStorageAdapter(dm, wal, mapper);
            this.storageAdapter.recover();
            return this.storageAdapter;
        }

        @PreDestroy
        public void shutdownStorage() {
            if (storageAdapter != null) {
                try {
                    storageAdapter.close();
                } catch (IOException ignored) {
                }
            }
        }

        @Bean
        public UserRepository userRepository(StoragePort s, ObjectMapper m) {
            UserRepository repo = new UserRepository(s, m);
            repo.load();
            return repo;
        }

        @Bean
        public SupplierRepository supplierRepository(StoragePort s, ObjectMapper m) {
            SupplierRepository repo = new SupplierRepository(s, m);
            repo.load();
            return repo;
        }

        @Bean
        public CustomerRepository customerRepository(StoragePort s, ObjectMapper m) {
            CustomerRepository repo = new CustomerRepository(s, m);
            repo.load();
            return repo;
        }

        @Bean
        public PurchaseOrderRepository purchaseOrderRepository(StoragePort s, ObjectMapper m) {
            PurchaseOrderRepository repo = new PurchaseOrderRepository(s, m);
            repo.load();
            return repo;
        }

        @Bean
        public AuditRepository auditRepository(StoragePort s, ObjectMapper m) {
            AuditRepository repo = new AuditRepository(s, m);
            repo.load();
            return repo;
        }

        @Bean
        public SettingsRepository settingsRepository(StoragePort s, ObjectMapper m) {
            SettingsRepository repo = new SettingsRepository(s, m);
            repo.load();
            return repo;
        }

        @Bean
        public AuthService authService(UserRepository users,
                                       PasswordHasher hasher,
                                       @Value("${enterprise.auth.secret:}") String secret) {
            return new AuthService(users, hasher, secret);
        }

        @Bean
        public ProductPort productPort(InventoryController inventoryController,
                                       SettingsRepository settingsRepository) {
            return new InventoryControllerProductPort(inventoryController, settingsRepository);
        }

        @Bean
        public SupplierService supplierService(SupplierRepository s, PurchaseOrderRepository p, AuditRepository a) {
            return new SupplierService(s, p, a);
        }

        @Bean
        public CustomerService customerService(CustomerRepository c, AuditRepository a) {
            return new CustomerService(c, a);
        }

        @Bean
        public PurchaseOrderService purchaseOrderService(PurchaseOrderRepository o, SupplierRepository s,
                                                         ProductPort p, AuditRepository a) {
            return new PurchaseOrderService(o, s, p, a);
        }

        @Bean
        public SettingsService settingsService(SettingsRepository r, AuditRepository a) {
            return new SettingsService(r, a);
        }

        @Bean
        public AuditService auditService(AuditRepository r) {
            return new AuditService(r);
        }

        @Bean
        public EnterpriseBootstrapRunner enterpriseBootstrapRunner(
                UserRepository users,
                SupplierRepository suppliers,
                CustomerRepository customers,
                SettingsRepository settings,
                PasswordHasher hasher) {
            return new EnterpriseBootstrapRunner(users, suppliers, customers, settings, hasher);
        }

        @Bean
        public FilterRegistrationBean<BearerAuthFilter> bearerAuthFilterRegistration(AuthService authService) {
            FilterRegistrationBean<BearerAuthFilter> reg = new FilterRegistrationBean<>();
            reg.setFilter(new BearerAuthFilter(authService));
            reg.addUrlPatterns("/api/*");
            reg.setOrder(1);
            return reg;
        }
    }

    public static class EnterpriseBootstrapRunner {
        private final UserRepository users;
        private final SupplierRepository suppliers;
        private final CustomerRepository customers;
        private final SettingsRepository settings;
        private final PasswordHasher hasher;

        public EnterpriseBootstrapRunner(UserRepository users,
                                         SupplierRepository suppliers,
                                         CustomerRepository customers,
                                         SettingsRepository settings,
                                         PasswordHasher hasher) {
            this.users = users;
            this.suppliers = suppliers;
            this.customers = customers;
            this.settings = settings;
            this.hasher = hasher;
        }

        @PostConstruct
        public void init() {
            DataSeeder.seed(users, suppliers, customers, settings, hasher);
        }
    }

    public static class BearerAuthFilter extends OncePerRequestFilter {
        public static final String ATTR_USER = "enterprise.currentUser";
        private static final Set<String> PUBLIC_PATHS = Set.of(
                "/api/health",
                "/api/auth/login",
                "/api/auth/register"
        );

        private final AuthService authService;

        public BearerAuthFilter(AuthService authService) {
            this.authService = authService;
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request,
                                        HttpServletResponse response,
                                        FilterChain filterChain) throws ServletException, IOException {
            // Allow CORS preflight requests
            if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
                filterChain.doFilter(request, response);
                return;
            }

            String path = request.getRequestURI();
            // Keep existing /api/products endpoints accessible without breaking existing frontend
            if (PUBLIC_PATHS.contains(path) || path.startsWith("/api/products")) {
                filterChain.doFilter(request, response);
                return;
            }

            String header = request.getHeader("Authorization");
            if (header == null || !header.startsWith("Bearer ")) {
                writeJsonError(response, 401, "Missing or invalid Authorization header");
                return;
            }

            String token = header.substring(7).trim();
            Optional<UserAccount> userOpt = authService.resolveToken(token);
            if (userOpt.isEmpty()) {
                writeJsonError(response, 401, "Invalid, expired, or revoked token");
                return;
            }

            UserAccount user = userOpt.get();
            if (!user.active) {
                writeJsonError(response, 403, "Account is disabled");
                return;
            }

            String method = request.getMethod().toUpperCase();
            boolean adminOnly = path.startsWith("/api/admin")
                    || path.startsWith("/api/audit")
                    || (path.startsWith("/api/settings") && "PUT".equals(method))
                    || (path.startsWith("/api/suppliers") && !"GET".equals(method));

            if (adminOnly && !"ADMIN".equals(user.role)) {
                writeJsonError(response, 403, "Forbidden: ADMIN role required");
                return;
            }

            if ("VIEWER".equals(user.role) && !"GET".equals(method) && !"/api/auth/logout".equals(path)) {
                writeJsonError(response, 403, "Forbidden: read-only role");
                return;
            }

            request.setAttribute(ATTR_USER, user);
            filterChain.doFilter(request, response);
        }

        private void writeJsonError(HttpServletResponse response, int status, String message) throws IOException {
            response.setStatus(status);
            response.setContentType("application/json");
            response.setCharacterEncoding("UTF-8");
            String escaped = message.replace("\\", "\\\\").replace("\"", "\\\"");
            response.getWriter().write("{\"error\":\"" + escaped + "\"}");
        }
    }

    @RestController
    @CrossOrigin
    public static class EnterpriseApiController {
        private final AuthService authService;
        private final SupplierService supplierService;
        private final CustomerService customerService;
        private final PurchaseOrderService purchaseOrderService;
        private final AuditService auditService;
        private final SettingsService settingsService;
        private final UserRepository userRepository;
        private final SupplierRepository supplierRepository;
        private final CustomerRepository customerRepository;
        private final PurchaseOrderRepository purchaseOrderRepository;
        private final AuditRepository auditRepository;
        private final PasswordHasher passwordHasher;

        public EnterpriseApiController(AuthService authService,
                                       SupplierService supplierService,
                                       CustomerService customerService,
                                       PurchaseOrderService purchaseOrderService,
                                       AuditService auditService,
                                       SettingsService settingsService,
                                       UserRepository userRepository,
                                       SupplierRepository supplierRepository,
                                       CustomerRepository customerRepository,
                                       PurchaseOrderRepository purchaseOrderRepository,
                                       AuditRepository auditRepository,
                                       PasswordHasher passwordHasher) {
            this.authService = authService;
            this.supplierService = supplierService;
            this.customerService = customerService;
            this.purchaseOrderService = purchaseOrderService;
            this.auditService = auditService;
            this.settingsService = settingsService;
            this.userRepository = userRepository;
            this.supplierRepository = supplierRepository;
            this.customerRepository = customerRepository;
            this.purchaseOrderRepository = purchaseOrderRepository;
            this.auditRepository = auditRepository;
            this.passwordHasher = passwordHasher;
        }

        private UserAccount currentUser(HttpServletRequest req) {
            return (UserAccount) req.getAttribute(BearerAuthFilter.ATTR_USER);
        }

        private String actorName(HttpServletRequest req) {
            UserAccount u = currentUser(req);
            return u == null ? "system" : u.username;
        }

        // --- Health ---
        @GetMapping("/api/health")
        public Map<String, Object> health() {
            return Map.of("status", "UP", "timestamp", Instant.now().toString());
        }

        // --- Auth & Profile ---
        @PostMapping("/api/auth/register")
        public ResponseEntity<?> register(@RequestBody RegisterRequest req) {
            UserAccount created = authService.register(req);
            String token = authService.issueToken(created);
            return ResponseEntity.status(HttpStatus.CREATED)
                    .body(Map.of("token", token, "user", AuthService.toSafeMap(created)));
        }

        @PostMapping("/api/auth/login")
        public ResponseEntity<?> login(@RequestBody LoginRequest req) {
            if (req == null || req.username == null || req.password == null) {
                return ResponseEntity.badRequest().body(Map.of("error", "username and password are required"));
            }
            Optional<UserAccount> user = authService.authenticate(req.username, req.password);
            if (user.isEmpty()) {
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                        .body(Map.of("error", "Invalid credentials or inactive account"));
            }
            String token = authService.issueToken(user.get());
            return ResponseEntity.ok(Map.of(
                    "token", token,
                    "username", user.get().username,
                    "role", user.get().role,
                    "user", AuthService.toSafeMap(user.get())
            ));
        }

        @PostMapping("/api/auth/logout")
        public Map<String, Object> logout(HttpServletRequest req) {
            String header = req.getHeader("Authorization");
            if (header != null && header.startsWith("Bearer ")) {
                authService.revoke(header.substring(7).trim());
            }
            return Map.of("ok", true);
        }

        @GetMapping("/api/auth/me")
        public Map<String, Object> me(HttpServletRequest req) {
            return AuthService.toSafeMap(currentUser(req));
        }

        @PutMapping("/api/auth/profile")
        public Map<String, Object> updateProfile(@RequestBody ProfileUpdateRequest body, HttpServletRequest req) {
            UserAccount updated = authService.updateProfile(currentUser(req).id, body);
            return AuthService.toSafeMap(updated);
        }

        @PostMapping("/api/auth/change-password")
        public Map<String, Object> changePassword(@RequestBody PasswordChangeRequest body, HttpServletRequest req) {
            authService.changePassword(currentUser(req).id, body);
            return Map.of("ok", true);
        }

        // --- Admin User Management ---
        @GetMapping("/api/admin/users")
        public List<Map<String, Object>> listUsers() {
            return authService.listUsersSanitized();
        }

        @PatchMapping("/api/admin/users/{id}/active")
        public Map<String, Object> setUserActive(@PathVariable long id, @RequestParam boolean active) {
            return AuthService.toSafeMap(authService.setUserActive(id, active));
        }

        // --- Suppliers ---
        @GetMapping("/api/suppliers")
        public List<Supplier> listSuppliers() {
            return supplierService.all();
        }

        @GetMapping("/api/suppliers/{id}")
        public Supplier getSupplier(@PathVariable long id) {
            return supplierService.byId(id)
                    .orElseThrow(() -> new NoSuchElementException("Supplier not found: " + id));
        }

        @PostMapping("/api/suppliers")
        public ResponseEntity<Supplier> createSupplier(@RequestBody SupplierRequest body, HttpServletRequest req) {
            Supplier created = supplierService.create(body, actorName(req));
            return ResponseEntity.status(HttpStatus.CREATED).body(created);
        }

        @PutMapping("/api/suppliers/{id}")
        public Supplier updateSupplier(@PathVariable long id, @RequestBody SupplierRequest body, HttpServletRequest req) {
            return supplierService.update(id, body, actorName(req))
                    .orElseThrow(() -> new NoSuchElementException("Supplier not found: " + id));
        }

        @DeleteMapping("/api/suppliers/{id}")
        public ResponseEntity<Void> deleteSupplier(@PathVariable long id, HttpServletRequest req) {
            if (!supplierService.delete(id, actorName(req))) {
                throw new NoSuchElementException("Supplier not found: " + id);
            }
            return ResponseEntity.noContent().build();
        }

        // --- Customers ---
        @GetMapping("/api/customers")
        public List<Customer> listCustomers() {
            return customerService.all();
        }

        @GetMapping("/api/customers/{id}")
        public Customer getCustomer(@PathVariable long id) {
            return customerService.byId(id)
                    .orElseThrow(() -> new NoSuchElementException("Customer not found: " + id));
        }

        @PostMapping("/api/customers")
        public ResponseEntity<Customer> createCustomer(@RequestBody CustomerRequest body, HttpServletRequest req) {
            Customer created = customerService.create(body, actorName(req));
            return ResponseEntity.status(HttpStatus.CREATED).body(created);
        }

        @PutMapping("/api/customers/{id}")
        public Customer updateCustomer(@PathVariable long id, @RequestBody CustomerRequest body, HttpServletRequest req) {
            return customerService.update(id, body, actorName(req))
                    .orElseThrow(() -> new NoSuchElementException("Customer not found: " + id));
        }

        @DeleteMapping("/api/customers/{id}")
        public ResponseEntity<Void> deleteCustomer(@PathVariable long id, HttpServletRequest req) {
            if (!customerService.delete(id, actorName(req))) {
                throw new NoSuchElementException("Customer not found: " + id);
            }
            return ResponseEntity.noContent().build();
        }

        // --- Purchase Orders ---
        @GetMapping("/api/purchase-orders")
        public List<PurchaseOrder> listPurchaseOrders() {
            return purchaseOrderService.all();
        }

        @GetMapping("/api/purchase-orders/{id}")
        public PurchaseOrder getPurchaseOrder(@PathVariable long id) {
            return purchaseOrderService.byId(id)
                    .orElseThrow(() -> new NoSuchElementException("Purchase order not found: " + id));
        }

        @PostMapping("/api/purchase-orders")
        public ResponseEntity<PurchaseOrder> createPurchaseOrder(@RequestBody PoCreateRequest body, HttpServletRequest req) {
            PurchaseOrder created = purchaseOrderService.create(body, actorName(req));
            return ResponseEntity.status(HttpStatus.CREATED).body(created);
        }

        @PostMapping("/api/purchase-orders/{id}/receive")
        public PurchaseOrder receivePurchaseOrder(@PathVariable long id, HttpServletRequest req) {
            return purchaseOrderService.receive(id, actorName(req));
        }

        @PostMapping("/api/purchase-orders/{id}/cancel")
        public PurchaseOrder cancelPurchaseOrder(@PathVariable long id, HttpServletRequest req) {
            return purchaseOrderService.cancel(id, actorName(req));
        }

        // --- Audit Logs ---
        @GetMapping("/api/audit")
        public List<AuditLog> queryAudit(@RequestParam(required = false) String entityType,
                                         @RequestParam(required = false) String entityId,
                                         @RequestParam(required = false) String user,
                                         @RequestParam(required = false) String from,
                                         @RequestParam(required = false) String to,
                                         @RequestParam(defaultValue = "200") int limit) {
            Instant fromTs = (from == null || from.isBlank()) ? null : Instant.parse(from);
            Instant toTs = (to == null || to.isBlank()) ? null : Instant.parse(to);
            return auditService.query(entityType, entityId, user, fromTs, toTs, limit);
        }

        // --- Settings ---
        @GetMapping("/api/settings")
        public AppSettings getSettings() {
            return settingsService.get();
        }

        @PutMapping("/api/settings")
        public AppSettings updateSettings(@RequestBody AppSettings body, HttpServletRequest req) {
            return settingsService.update(body, actorName(req));
        }

        // --- Demo Reset (Admin only via /api/admin/reset) ---
        @PostMapping("/api/admin/reset")
        public Map<String, Object> resetDemo(@RequestBody ResetRequest body, HttpServletRequest req) {
            if (body == null || !Boolean.TRUE.equals(body.confirm)) {
                throw new IllegalArgumentException("confirm=true is required");
            }
            purchaseOrderRepository.clearAll();
            supplierRepository.clearAll();
            customerRepository.clearAll();
            auditRepository.clearAll();
            userRepository.clearAll();
            DataSeeder.seed(userRepository, supplierRepository, customerRepository, settingsService.repo, passwordHasher);
            auditRepository.record(actorName(req), "SYSTEM", "0", "RESET", null, "SEEDED", null, "Demo data reset");
            return Map.of("ok", true);
        }

        // --- Exception Mapping ---
        @ExceptionHandler(IllegalArgumentException.class)
        public ResponseEntity<Map<String, Object>> handleBadRequest(IllegalArgumentException ex) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(Map.of("error", ex.getMessage()));
        }

        @ExceptionHandler(NoSuchElementException.class)
        public ResponseEntity<Map<String, Object>> handleNotFound(NoSuchElementException ex) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("error", ex.getMessage()));
        }

        @ExceptionHandler(IllegalStateException.class)
        public ResponseEntity<Map<String, Object>> handleConflict(IllegalStateException ex) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("error", ex.getMessage()));
        }
    }
}
