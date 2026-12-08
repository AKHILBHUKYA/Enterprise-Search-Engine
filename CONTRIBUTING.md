# Contributing

## Development Guidelines

This repository follows a structured development workflow to maintain code quality, stability, and consistency across all components.

Since the project includes core database-engine components such as the B+Tree, buffer pool, write-ahead log (WAL), and transaction management, every change should be implemented and tested carefully.

## Branching Strategy

- `main` — Stable branch. All code must compile and pass `mvn test`.
- Feature branches — Create a separate branch for each feature or task.

Examples:
- `feature/buffer-pool`
- `feature/bplus-tree`
- `feature/wal-recovery`
- `feature/concurrency-control`
- `feature/inventory-api`

## Development Workflow

### 1. Update the Main Branch

Always start with the latest version of the repository.

```bash
git checkout main
git pull origin main
```

### 2. Create a Feature Branch

Create a dedicated branch for the feature being developed.

```bash
git checkout -b feature/your-feature-name
```

### 3. Implement and Test Changes

- Follow the existing project structure and coding conventions.
- Keep changes focused on a single feature or task.
- Avoid unnecessary modifications to unrelated components.
- Add or update unit tests for new functionality.
- Verify that existing functionality remains intact.

Run the test suite:

```bash
mvn test
```

### 4. Commit Changes

Use clear, descriptive commit messages.

```bash
git add .
git commit -m "Implement buffer pool management"
```

### 5. Push the Feature Branch

```bash
git push -u origin feature/your-feature-name
```

### 6. Review and Merge

- Review changes before merging.
- Ensure all relevant tests pass.
- Resolve merge conflicts carefully.
- Merge only stable and verified changes into `main`.

## Core Development Areas

Development is organized around the following components:

- **Storage Engine:** Page management and disk operations.
- **Buffer Pool:** Page caching and LRU-based eviction.
- **Indexing:** B+Tree structure and indexing operations.
- **Write-Ahead Logging:** Durable log records and recovery.
- **Transaction Management:** Locking, isolation, and concurrency control.
- **Inventory API:** Inventory operations and reservation management.

## Code Quality Rules

1. Keep the `main` branch stable.
2. Never merge code that fails the test suite.
3. Write tests for new features and bug fixes.
4. Preserve existing API contracts unless a change is intentional.
5. Avoid introducing unnecessary dependencies.
6. Document important architectural and implementation decisions.
7. Validate changes involving storage, indexing, transactions, and recovery carefully.

## Build and Test

Requirements:
- JDK 17 or later
- Apache Maven

Build the project:

```bash
mvn clean install
```

Run tests:

```bash
mvn test
```

## Contribution Principles

Every contribution should prioritize correctness, maintainability, reliability, and backward compatibility.

All changes should be reviewed and tested before becoming part of the stable codebase.
