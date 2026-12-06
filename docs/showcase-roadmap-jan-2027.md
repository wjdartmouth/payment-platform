# January 2027 Showcase Roadmap

**Target:** a credible, locally runnable portfolio demo by **January 31, 2027**.
**Current baseline:** commit 3843ee0 includes the transfer core, outbox publisher and projection, reconciliation endpoint, and Prometheus metrics. Runtime verification remains outstanding.

This plan prioritizes a stable demo and clear evidence. It does not expand the project into real payment processing: use synthetic accounts only, keep the service local, and make no production-readiness claims.

## Weekly milestones

| Week | Dates (Hong Kong time) | Work | Acceptance evidence |
| --- | --- | --- | --- |
| 1 | Dec 7–13 | Establish Java 25, Maven, and PostgreSQL/Docker environment. Build and start the service; resolve compile, startup, or Flyway issues. | Clean startup, Flyway V1/V2 applied, readiness endpoint succeeds, setup steps reproduced from the README. |
| 2 | Dec 14–20 | Exercise transfer posting, same-key replay, key/body mismatch, insufficient funds, currency mismatch, and competing transfers. Add focused automated coverage for the accounting and idempotency invariants. | Repeatable local checks show correct balances, one debit/credit pair, no overdraw, and stable replay behavior. |
| 3 | Dec 21–27 | Exercise outbox delivery, consumer deduplication, retry delay, lease expiry/recovery, and dead-letter handling in disposable data. | Each posted transfer yields one projection; failure and recovery behavior is recorded in the runbook. |
| 4 | Dec 28–Jan 3 | Validate reconciliation on clean and transferred data, inspect Prometheus output, and confirm V2 migration behavior on a representative pre-existing database. | Reconciliation reports balanced after valid transfers and identifies a deliberately introduced discrepancy; metric endpoint is scrapeable. |
| 5 | Jan 4–10 | Implement paginated account ledger history with stable ordering and cursor validation; document response and error behavior. | Demo can follow a transfer from account history to transfer detail; pagination has no duplicates or gaps across pages. |
| 6 | Jan 11–17 | Harden local operation: validate configuration, improve error responses, review secret handling and port exposure, and clarify unauthenticated demo limits. | A fresh clone can be run with documented local-only values; no secrets or real data are required. |
| 7 | Jan 18–24 | Prepare a short demo walkthrough, seeded scenario, architecture diagram, and sample API calls. Rehearse from a clean database. | A 3–5 minute walkthrough works from the README, with expected responses and no manual database repair. |
| 8 | Jan 25–31 | Final regression pass, fix only release-blocking issues, refresh README/runbook, choose a license, and tag a showcase release candidate. | Main branch is clean; build and key behavior checks pass; release notes and known limitations are accurate. |

## Weekly working rhythm

1. Start from the current main and identify the week's acceptance evidence.
2. Implement only that week's scoped work; avoid unrelated features.
3. Run the relevant local checks when the required toolchain is available.
4. Update the README or runbook with any changed setup or behavior.
5. Record blockers and carry them forward explicitly; do not mark a milestone complete without its acceptance evidence.

## Scope and dependency notes

- Week 1 is the critical path. If Java 25, Maven, or PostgreSQL/Docker remains unavailable, resolve that before adding features.
- The feature work is a portfolio demonstration, not a payment product. Authentication, payment rails, card data, customer onboarding, and production deployment are out of scope for this January target.
- Keep GitHub Actions optional; local checks are sufficient if hosted CI capacity is limited.
- A license should be selected by Week 8 before presenting the repository as open source.
