# Settlement Ledger

**Both legs. One settlement.**

An AI-assisted Java/Spring Boot portfolio prototype of a synthetic securities settlement batch. This goes beyond a payment-status simulator: opposing instructions are netted across accounts, and cash and security movements are committed atomically inside one relational transaction. A fault after the cash writes must leave no partial settlement.

This application models internal local settlement accounting with invented counterparties and instruments. It does not execute trades, transfer real funds, connect to an exchange or settlement system, or implement production custody or clearing.

## Run

Requirements: **Java 21 JDK** and **Maven 3.9+**.

```bash
mvn test
mvn spring-boot:run
```

Open [http://127.0.0.1:8080](http://127.0.0.1:8080). The app uses H2 in memory, initializes fictional account positions and USD cents on startup, and binds to loopback. Stop with Ctrl+C. Restart resets the demo's state.

For an API demo in a second terminal, optionally use Python 3:

```bash
python scripts/demo.py
```

The script exercises real REST endpoints and checks the expected ledger and account movements, including rollback and retry. Use a freshly started server for deterministic starting inventory.

## The settlement problem

ALPHA buys 8 ACME shares from BETA for $80 each and sells 6 back at the same price. The **net** obligation is two shares and $160, rather than gross movements of fourteen shares and $1,120. When both legs commit, neither participant is left with only the securities or only the cash side applied.

| Participant | Cash delta | ACME delta |
|---|---:|---:|
| ALPHA | −$160.00 | +2 |
| BETA | +$160.00 | −2 |

The dashboard shows the net obligations before posting. Try these actions:

1. **Create sample batch**. It records two unique trade events, calculates the four net account/asset obligations, and shows no posted ledger.
2. **Replay first event**. The stored event is returned as a replay, not booked twice.
3. **Fail after cash writes**. An intentional service failure happens inside the database transaction. Cash, positions and ledger remain unchanged, the batch is OPEN and a failed-attempt audit entry is recorded separately.
4. **Settle atomically**. Net cash and positions commit together, along with the ledger and SETTLED state.
5. **Settle atomically** again. The result is an idempotent replay; no new movement.

## Architecture

```mermaid
flowchart LR
  UI["Browser / API client"] --> REST["REST controller"]
  REST --> SERVICE["Settlement application service"]
  SERVICE --> RULES["Domain: Trade, Delta, Batch"]
  RULES --> NET["Deterministic per-account asset netting"]
  SERVICE --> TX["Single database transaction"]
  NET --> TX
  TX --> CASH["Cash and security balances"]
  TX --> JOURNAL["Net ledger entries"]
  TX --> STATE["Batch state + audit"]
  SERVICE --> RECON["Recompute net obligations and compare to posted ledger"]
```

### Domain boundaries

- **Capture:** accept a unique event ID, explicit buyer/seller, instrument, quantity and integer minor-unit price. Exact duplicate events are idempotent; a conflicting payload or cross-batch duplicate is rejected.
- **Settlement:** an OPEN batch with at least one trade computes net deltas. Every resulting balance must remain nonnegative. A transaction applies all cash deltas, then all security deltas, writes the matching ledger and changes the state to SETTLED. A failure rolls the whole transaction back.
- **Reconciliation:** rederive expected obligations independently from captured events and compare the ordered entries to the ledger. Check zero net cash and each security asset across the batch, and check nonnegative balances. OPEN batches should have no posted ledger.
- **Audit:** append input acceptance and settlement events. Failed attempt evidence is written after rollback in a separate transaction; it is not part of the failed posting.

### Concurrency

The local relational gate row is locked with `SELECT … FOR UPDATE` before each domain mutation. This serializes settlement/capture and balance validation, preventing two competing batches from consuming the same cash or securities in the demo. This is an intentionally conservative throughput tradeoff; a production design would instead use database-specific concurrency semantics, deterministic account lock ordering, and idempotent messaging with transaction/outbox boundaries.

Ledger uniqueness is enforced by batch/account/asset, and captured event IDs are globally unique in the demo database. No distributed exactly-once claim is made.

### REST contract

| Method | Endpoint | Purpose |
|---|---|---|
| POST | `/api/batches` | Open or retrieve an existing ID; body `{"batchId":"batch1"}` |
| POST | `/api/batches/{id}/trades` | Capture/replay one trade event |
| GET | `/api/batches/{id}` | Status, trades, net obligations, ledger, audit |
| POST | `/api/batches/{id}/settle` | Settle/replay; body `{"simulateFailureAfterCash":false}` |
| GET | `/api/batches/{id}/reconciliation` | Recomputed obligations and consistency checks |
| GET | `/api/balances` | Synthetic account positions and integer cash cents |

Sample trade request:

```json
{"eventId":"trade-1","buyer":"ALPHA","seller":"BETA","instrument":"ACME","quantity":8,"priceCents":8000}
```

Business errors include stable codes: conflict (409), missing batch (404), invalid trade (400), injected transaction failure (503), and insufficient cash or securities (409). A replay uses the original batch and event identity rather than creating another transfer.

## Verification

The verified local suite passed **17 tests** (0 failures/errors/skips) on Java 21, Spring Boot 3.5.10 and H2. The tests exercise a real Spring Boot application rather than mocked repository methods. The local runtime image required the equivalent Java 21 source/target compiler flags because its release archive was unavailable; a full JDK uses the standard Maven commands above. Cases cover duplicate capture, cross-batch conflict, validation and unknown assets, netting, cash/position constraints, transaction rollback after cash writes, retry, zero net batches, distinct terminal replay, competing settlements, concurrent identical settlement, tampered-ledger detection, rejection of fractional amounts at the JSON boundary, and the actual HTTP entrypoint.

The executable Spring Boot jar and external Python HTTP demo were verified locally, and Chromium smoke testing at 1440px and 390px covered capture, idempotent replay, injected failure/rollback, retry, consistency, and no page errors or horizontal overflow.

To run the package: `mvn package` then `java -jar target/settlement-ledger-1.0.0.jar`.

The GitHub Actions configuration is provided to run Maven verification on a Java 21 runner; [Hosted Java CI passed on the default branch](https://github.com/BulentEmreMollamehmetoglu/settlement-ledger/actions/runs/50884564931).

## Scope and tradeoffs

This is an in-memory single-instance H2 demonstration, not a persistent or production-grade ledger. The service demonstrates atomic delivery-versus-payment in **one database**, not cross-institution DvP. It does not implement external cash/security movement, multilateral CCP obligations, legal settlement finality, fees, FX, market data, compliance, authenticated operators, real credentials, settlement date conventions, or corporate actions.

The reconciliation detects mismatch between the captured events and batch journal; this is not an external custodian reconciliation nor a complete tamper-evident accounting system. Future work: PostgreSQL integration testing, transactional outbox and inbox, authenticated operations, persistent audit, metrics, reconciliation reports, and fault injection across services. No AWS deployment or cloud validation is claimed.
