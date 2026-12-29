# Project Documentation

This folder contains the planning, architecture, and decision documentation for the gaming e-commerce platform. It is the source of truth: if a spec, a plan or a comment disagrees with it, these docs win. Read these in order if you're new to the project.

## Documents

| # | Document | Purpose |
|---|---|---|
| 00 | [Vision and scope](./00-vision-and-scope.md) | What we're building, why, and what's explicitly out of scope |
| 01 | [Tech stack](./01-tech-stack.md) | Languages, frameworks, infrastructure — with rationale |
| 02 | [Business logic and use cases](./02-business-logic-and-use-cases.md) | Domain model, actors, user stories, core flows |
| 03 | [Architecture](./03-architecture.md) | Services, communication patterns, data stores, observability |
| 04 | [Scalability and NFRs](./04-scalability-and-nfr.md) | Non-functional requirements, load targets, scaling strategy |
| 05 | [Roadmap](./05-roadmap.md) | Phased delivery plan with exit criteria |
| 06 | [Decision log](./06-decision-log.md) | Architecture Decision Records — what was decided and what was rejected |
| 07 | [Design brief](./07-design-brief.md) | Storefront screens, user flows, and product context for UI design |
| 08 | [Design system](./08-design-system.md) | Canonical tokens: colors, typography, spacing, components, motion |
| 09 | [Data model](./09-data-model.md) | Full DB schema for gg_catalog, gg_orders, gg_inventory, and the Kafka events |
| 10 | [Test cards](./10-test-cards.md) | Stripe test cards for checkout and refunds, and what the app does with each |
| 11 | [Code health](./11-code-health.md) | Snapshot from 2026-12-28: bugs, outdated parts, wrong docs, missing tests |
| 12 | [SDD workflow](./12-sdd-workflow.md) | How a feature goes from an idea to merged code |

## How to use these docs

- **Before starting a feature**: follow 12. The roadmap (05) says which one is next.
- **When making a non-trivial decision**: add an ADR to doc 06. Future-you will thank present-you.
- **When scope wants to creep**: go to doc 00, find the non-goals section, and either say no or consciously update the doc.
- **When touching the DB**: read doc 09 first, and update it in the same pull request.
