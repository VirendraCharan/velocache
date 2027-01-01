# Engineering Guidelines

## Engineering standards
- Follow the existing architecture and naming conventions.
- Prefer maintainable, focused changes over unnecessary abstractions.
- Preserve tenant isolation, authentication, and data integrity.
- Never expose credentials or secrets.
- Never fabricate benchmark results or test outcomes.
- Keep documentation consistent with the implementation.

## Development workflow
- Read relevant source files before implementation.
- Read-only inspections require no approval.
- An explicitly approved task prompt authorizes implementation within its stated scope. Do not request duplicate approval.
- Regression tests, minor corrections, and verification within approved scope may proceed without additional approval.
- Explicitly authorized private documentation updates may proceed directly after preflight.
- Stop and request approval for substantial architectural changes, security policy changes, database migrations, destructive operations, deployment, or unexpected scope expansion.
- Work on one logical task at a time.
- Avoid unrelated refactoring and dependency upgrades.
- Never stage, commit, push, merge, create, or delete Git branches automatically.
- Use conventional commit messages when suggesting commits.
- Preserve existing Git history.

## Testing
- Run relevant tests after implementation.
- Use isolated Testcontainers infrastructure for Java integration tests.
- Never run destructive tests against application databases.
- Never weaken assertions or skip failing tests to obtain passing results.
- Report actual test counts, failures, and limitations.

## Documentation
- Keep public documentation focused on technical architecture, engineering decisions, setup, testing, and verified results.
- Avoid unsupported claims about performance, scalability, or production readiness.

## Verified test commands
- Java (Windows): `.\mvnw.cmd clean test`
- Java (Linux): `sh ./mvnw clean test`
- Simulator: `python -m unittest discover -s simulator -p "test*.py" -v`
- Forecaster: `python -m unittest discover -s forecaster -p "test*.py" -v`
