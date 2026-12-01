# Repository conventions

## Java imports

- Use simple type names with explicit top-of-file imports, including annotations, annotation arguments, fields, parameters, generics, constructors, catch clauses, and class literals. This applies to production and test Java code.
- Write `@Autowired` with `import org.springframework.beans.factory.annotation.Autowired;`, never an inline fully qualified annotation. Preserve all annotation parameters and behavior.
- Import enum types used in annotations too: `@Transactional(isolation = Isolation.READ_COMMITTED)` and `@EnabledOnOs({OS.LINUX, OS.MAC})`.
- Do not introduce wildcard imports or duplicate imports. Same-package and `java.lang` types need no imports.
- Keep a fully qualified reference only for a genuine simple-name collision; import the more-used type and explain the conflicting reference with a short English comment.
- Before committing, inspect the changed Java source and tests for inline fully qualified names, and compile both source sets. Compilation alone does not enforce this style.
- Source-code comments must be in English; user-facing localized text is exempt.

## Local startup

- The configured local models and database live under the repository root `data/`, not `mateclaw-server/data/`.
- In a worktree, use the configured primary checkout's data and workspace paths instead of creating an unconfigured worktree-local database.
- Start the backend from the repository root with explicit root-based paths:

```bash
SPRING_DATASOURCE_URL="jdbc:h2:file:$PWD/data/mateclaw;MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE" \
MATECLAW_WORKSPACE_SANDBOX_ROOT="$PWD/data/workspace" \
mvn -pl mateclaw-server spring-boot:run
```

- Start the UI from `mateclaw-ui/` with `npm run dev -- --host 127.0.0.1`; use `http://localhost:5173/`.
