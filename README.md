# aiops-context-starter

A lightweight, reusable **Spring Boot 3.4+ / Spring AI 1.0+** starter library that provides pluggable **long-term episodic memory** (`LongTermMemoryStore` backed by [Mem0](https://github.com)) and zero-boilerplate **Langfuse OpenTelemetry observability** (`ObservationFilter` + `ObservationPredicate`).

Designed for enterprise Java 21 multi-agent systems that need cross-session user memory, token-efficient context retrieval, and clean LLM trace telemetry without duplicating infrastructure code across services.

---

## Features

- **Pluggable Long-Term Memory (`LongTermMemoryStore`):**
  - Clean 3-method Java interface (`searchMemories`, `getAllMemories`, `addConversationTurn`) backed out of the box by `Mem0MemoryService`.
  - Automatic `NoOpMemoryStore` fallback when `aiops.mem0.enabled=false`, plus `@ConditionalOnMissingBean` support so any downstream service can swap in a custom implementation (e.g., Zep, Postgres, or mock stores in JUnit tests).
  - **Anti-Echo-Chamber Writes (`user-only-writes: true`):** Sends only `user` messages to Mem0 by default so verbose assistant responses never pollute long-term user facts.
  - **Similarity Cutoff & Top-K Cap (`min-score: 0.35`, `search-limit: 5`):** Filters out low-relevance vector matches before they enter the LLM prompt.
- **Zero-Code-Invasion Langfuse OTel Observability:**
  - `LangfuseSpanObservationFilter`: Automatically copies Spring AI `ChatModelObservationContext` prompts and completions onto `gen_ai.prompt` and `gen_ai.completion` OpenTelemetry span attributes for native Langfuse v3 trace rendering and LLM-as-a-Judge evaluation.
  - `LangfuseObservationPredicate`: Drops noisy `spring.security.*` filterchain spans, `/actuator` health probes, static UI assets, and configurable polling endpoints before span creation.

---

## Installation

### 1. Build & Install Locally
Clone the repository and install the artifact into your local Maven repository (`~/.m2`):

```bash
git clone <YOUR_REPO_URL>/aiops-context-starter.git
cd aiops-context-starter
mvn clean install
```

### 2. Add Dependency to Your Spring Boot Service
In your consuming service's `pom.xml`:

```xml
<dependency>
    <groupId>com.aiops</groupId>
    <artifactId>aiops-context-starter</artifactId>
    <version>0.1.0-SNAPSHOT</version>
</dependency>
```

*(If building inside a multi-stage Docker build, copy `aiops-context-starter` into your build stage and run `mvn -f aiops-context-starter/pom.xml clean install -DskipTests -B` before packaging your application.)*

---

## Configuration (`application.yml`)

All properties are optional and use sensible defaults:

```yaml
aiops:
  mem0:
    enabled: true
    base-url: ${MEM0_BASE_URL:http://mem0:8000}
    search-limit: ${MEM0_SEARCH_LIMIT:5}
    min-score: ${MEM0_MIN_SCORE:0.35}
    user-only-writes: true
  langfuse:
    enabled: true
    drop-security-spans: true
    ignored-get-prefixes:
      - /api/blackboard/sessions
      - /actuator
      - /assets/

spring:
  ai:
    chat:
      observations:
        log-prompt: true
        log-completion: true

management:
  tracing:
    enabled: true
    sampling:
      probability: 1.0
  otlp:
    tracing:
      endpoint: ${OTLP_TRACING_ENDPOINT:http://localhost:3000/api/public/otel/v1/traces}
      headers:
        Authorization: ${OTLP_TRACING_AUTH_HEADER:}
```

---

## Usage

### Injecting `LongTermMemoryStore`
Spring Boot's `AiopsContextAutoConfiguration` automatically registers `Mem0MemoryService` (or `NoOpMemoryStore` when disabled):

```java
@Service
public class ConciergeSynthesisService {

    private final LongTermMemoryStore memoryStore;

    public ConciergeSynthesisService(LongTermMemoryStore memoryStore) {
        this.memoryStore = memoryStore;
    }

    public List<String> recallUserContext(String userId, String query) {
        return memoryStore.searchMemories(userId, query, 5);
    }

    public void recordUserTurn(String userId, String userPrompt, String assistantReply) {
        memoryStore.addConversationTurn(userId, userPrompt, assistantReply);
    }
}
```

### Replacing Mem0 With a Custom Store
Define your own `@Component` implementing `LongTermMemoryStore`—the starter's `@ConditionalOnMissingBean(LongTermMemoryStore.class)` automatically backs off:

```java
@Component
public class CustomPostgresMemoryStore implements LongTermMemoryStore {
    // Custom implementation
}
```

---

## Project Structure

```text
aiops-context-starter/
├── pom.xml
└── src/main/
    ├── java/com/aiops/context/
    │   ├── config/
    │   │   ├── AiopsContextAutoConfiguration.java
    │   │   └── AiopsContextProperties.java
    │   ├── memory/
    │   │   ├── LongTermMemoryStore.java
    │   │   ├── Mem0MemoryService.java
    │   │   └── NoOpMemoryStore.java
    │   └── observability/
    │       ├── LangfuseObservationPredicate.java
    │       └── LangfuseSpanObservationFilter.java
    └── resources/META-INF/spring/
        └── org.springframework.boot.autoconfigure.AutoConfiguration.imports
```

---

## Requirements

- **Java 21+**
- **Spring Boot 3.4+**
- **Spring AI 1.0+** *(optional; required only if using `LangfuseSpanObservationFilter`)*
