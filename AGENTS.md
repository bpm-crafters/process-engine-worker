# AGENTS.md

An annotation-based worker for the Process Engine API, published to Maven Central. `core` holds the worker logic, `spring-boot-starter` the auto-configuration, and `spring-boot-idempotency-registry-jpa` an optional registry.

- **Verify gate:** `./mvnw clean verify -B -ntp -T4` with JDK 21. The integration tests in `itest/` use Testcontainers and need a running container engine.
- **Faster loop:** `./mvnw verify -DskipExamples -DskipITests`
- **Keep `core` free of Spring:** the build fails on a Spring dependency there. Wiring and properties belong in the starter.
- **The annotations and their defaults are public API.** Update `docs/` and the README together with them.
- **Branch from `develop`** and target it with pull requests. A push to `master` publishes a release.
