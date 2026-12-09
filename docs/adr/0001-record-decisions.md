# 0001. Record decisions as ADRs

- Status: accepted
- Date: 2026-12-04

## Context
The project will span many working sessions and, later, contributors. Decisions must survive without conversation history.

## Decision
Every non-trivial decision is one short ADR in `docs/adr/`, numbered in order. An accepted ADR is never edited except to mark it superseded; a changed decision is a new ADR that says what it replaces.

## Consequences
New sessions read `docs/STATUS.md`, `docs/ROADMAP.md` and the ADR list instead of relying on memory.
