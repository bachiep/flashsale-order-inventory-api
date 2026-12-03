# Contributing

Thank you for contributing to **Flash-Sale Order & Inventory Reservation API**.

## Development Setup

```bash
# Prerequisites: Java 21+, Maven Wrapper (./mvnw); Docker optional for Postgres/Redis smoke tests
git clone https://github.com/bachiep/flashsale-order-inventory-api.git
cd flashsale-order-inventory-api
./mvnw -B verify
```

The default `dev` / `test` profiles run standalone against H2 (`MODE=PostgreSQL`), Flyway migrations, and Caffeine cache with zero `.env` or Docker setup required.

## Workflow

1. **Open an Issue** describing the bug or enhancement.
2. **Create a branch** from `main`: `feat/issue-<n>-<slug>` or `fix/issue-<n>-<slug>`.
3. **Add tests** covering normal paths, validation errors, and concurrency edge cases.
4. **Follow Conventional Commits**: `feat(inventory): add batch reservation (#12)`.
5. **Verify locally** before pushing: `./mvnw -B verify`.
6. **Open a Pull Request** referencing the issue: `Closes #<n>`.

## Code Standards

- Java 21 with Virtual Threads enabled via `spring.threads.virtual.enabled: true` (`open-in-view: false`).
- Spring Boot 3.4 conventions: constructor injection and narrow `@Transactional` boundaries.
- Enforce deterministic `java.time.Clock` injection for expiry and token lifetimes.
- Maintain JaCoCo instruction coverage `>= 75%` enforced by the Maven `verify` build gate.

## Docker Smoke Tests

```bash
cp .env.example .env
docker compose up -d --build
python3 benchmarks/run_load_benchmark.py --base-url http://127.0.0.1:8101
docker compose down -v
```
