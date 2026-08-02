# Transactional Inventory & Reservation Engine

A backend infrastructure service that manages inventory and temporary
reservations (e-commerce / ticketing / logistics style). Instead of relying
on PostgreSQL, this project implements its own storage engine underneath:
transactions, locking/isolation, B+Tree indexes, a buffer pool cache, WAL
crash recovery, idempotency, reservation expiration, and concurrency control.

## Build order (do NOT skip ahead)

1. **Storage layer** — `Page` + `DiskManager` (done)
2. **Buffer pool** — in-memory page cache with LRU eviction (next)
3. **B+Tree index** — single-threaded first, no locking
4. **WAL + crash recovery** — ARIES-style redo/undo
5. **Concurrency control** — latch coupling on the tree, 2PL/MVCC for txns
6. **Reservation/inventory API** — sits on top of a working engine

Each layer must be correct and tested before the next one is built on top of
it. Concurrency bugs are much easier to debug when the single-threaded logic
underneath is already proven correct.

## Project structure

\```
src/main/java/com/paarth/engine/
  storage/     Page, DiskManager, (BufferPoolManager next)
  index/       B+Tree (later)
  wal/         Write-ahead log + recovery (later)
  txn/         Lock manager, transaction manager (later)
  engine/      Glues everything together (later)
  api/         HTTP layer for reservations/inventory (later)
\```

## Getting started

Requires JDK 17+ and Maven.

\```bash
mvn test
\```

## Contributing (for the two of us)

See `CONTRIBUTING.md` for the branching workflow we're using.