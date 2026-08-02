# Working together on this repo

Two of us are building this, so a bit of process up front saves a lot of
merge-conflict pain later — especially since a lot of this code (B+Tree,
buffer pool, WAL) is easy to break subtly.

## Branching model

- `main` — always compiles, always passes `mvn test`. Never commit directly here.
- Feature branches — one per layer/task, e.g.:
  - `feature/buffer-pool`
  - `feature/bplus-tree-insert`
  - `feature/wal-recovery`

## Workflow

1. Pull latest `main` before starting anything:
   \```bash
   git checkout main
   git pull origin main
   \```
2. Create a branch for your task:
   \```bash
   git checkout -b feature/buffer-pool
   \```
3. Commit as you go, with clear messages:
   \```bash
   git add .
   git commit -m "Add LRU eviction to BufferPoolManager"
   \```
4. Push your branch and open a Pull Request on GitHub:
   \```bash
   git push -u origin feature/buffer-pool
   \```
5. The other person reviews the PR before it merges into `main`.

## Splitting the work

- Person A: Buffer pool + B+Tree
- Person B: WAL + recovery
- Come together for: concurrency control (touches both, pair on it)
- Either: reservation/inventory API once the engine is stable

## Rules to avoid pain

- Never merge a branch that doesn't pass `mvn test`.
- If you touch a class the other person is actively working on, say so first.
- Small, frequent PRs beat one giant PR at the end.