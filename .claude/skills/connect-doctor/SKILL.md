---
name: connect-doctor
description: Diagnose GridOS Connect SDK setup in this example project. Use when a developer asks to check their setup or fix JDK, Maven, Artifactory, proxy, example-test, or SDK-managed local test server failures.
---

# Connect doctor

The project's `connect-doctor` is the diagnostic authority. Use its results, not separate checks or guesses. Work from the example project root, where `pom.xml` and the launchers live.

1. Run `./connect-doctor --json` on macOS/Linux or `connect-doctor.cmd --json` on Windows. Allow at least 15 minutes for the first run; the example test may download a large SDK. Capture the exit code and **stdout only**: stderr may contain JVM notices or sensitive environment values. If you cannot run commands, ask the developer to run the appropriate command and paste its **redacted** output and exit code. The launcher can fail before producing JSON if Java is unavailable; ask the developer for its redacted error message in that case.
2. Read the one JSON array on stdout. Each result has `id`, `title`, `status`, `detail`, and `nextStep`; follow their order, not specific `id` values. If stdout is absent, malformed, or inconsistent with the exit code, say the diagnosis is incomplete and ask the developer to inspect the launcher error locally. A `SKIPPED` check is not a pass. Explain the **first `FAIL`**, or the first `SKIPPED` check when nothing failed, in plain language using its `detail` and `nextStep`. Mention other warnings without burying the first blocker.
3. Give the developer the doctor's next step and a concrete safe example when useful. Open [fix examples](references/fixes.md) only for the reported kind of problem. Have the developer apply changes to their own machine; ask for confirmation before proceeding. Never open `settings.xml` or `settings-security.xml`, request credentials, inspect environment values, or reproduce a token in the conversation. The developer uses the snippets locally and pastes only redacted doctor output. For an SDK-managed local test server problem, use the doctor's guidance; do not make separate endpoint or process checks.
4. Rerun the doctor after each fix, or ask the developer to rerun it and paste redacted results. Continue with the next failure until the doctor exits 0, or the developer accepts remaining warnings and chooses to stop. Report the final exit code, remaining warnings or skipped checks, and what is verified. Exit 0 with an executed example test verifies setup; a skipped test or nonzero exit does not. Stop when the developer declines a fix or an external prerequisite blocks it.

The doctor checks this example project's setup, not every integration flow or external service.
