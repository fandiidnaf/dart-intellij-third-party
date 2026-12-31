# Workspace Agent Guidelines & Architecture Docs

This directory contains workspace customizations, rules, skills, and design documentation for AI agents working on `dart-intellij`.

## Rules

- [`websocket-design.md`](rules/websocket-design.md): Guidelines and intentions for WebSocket.

## Design Documents

- [`websocket-design.md`](design-docs/websocket-design.md): Full architectural design document for WebSocket.

## Automated Verification (Loop Engineering)

Deterministic checks (anti-gaming, secret scan, styleguide rules, vendored-path guard, script/config validation, and Gradle compilation/tests) are enforced by `scripts/loop/verify.sh` (`fast` | `commit` | `full` | `mark-reviewed` | `status`). See [`scripts/loop/review-prompt.md`](../scripts/loop/review-prompt.md) for the fresh-context independent review protocol and [`CUSTOM_FORK.md`](../CUSTOM_FORK.md) for setup and override flags.
