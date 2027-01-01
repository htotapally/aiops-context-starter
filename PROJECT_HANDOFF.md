Please lock the following project context so we can continue seamlessly:

### 1. Workspace & Stack (`/mnt/c/Users/htota/mcp/`)
1. **`aiops-context-starter` (`0.1.0-SNAPSHOT`):** Reusable Java 21 + Spring Boot 3.4 + Spring AI 1.0 starter library.
   - **Layer 1 (Observability):** `LangfuseSpanObservationFilter`, `LangfuseObservationPredicate`, `LangfuseObservationHandler`.
   - **Layer 2 (Long-Term Memory):** `LongTermMemoryStore`, `Mem0MemoryService` (`userOnlyWrites=true`, `minScore=0.35`, `searchLimit=5`, `ScoredMemory`), `NoOpMemoryStore`.
   - **Layer 3 (Blackboard + HITL Flyweight + Multi-Extractor SPI):**
     - `RedisStreamBlackboardBus`, `BlackboardWorkerLoop` (Java 21 Virtual Threads), `BlackboardStateStore` (Lua CAS optimistic locking), `RedisBlackboardRepository`.
     - **GoF Flyweight (`com.aiops.context.hitl`):** `HitlPolicyFlyweight` (`DEFAULT_ADVISORY`, `STRICT_MUTATION`) + `HitlPolicyFlyweightFactory`.
     - **Calibrated-CI Entity Extraction SPI (`com.aiops.context.extraction`):** `EntityExtractor<T>`, `ExtractionResult<T>` (`ciLow`, `ciHigh`, `ambiguous`, `candidateLabels`, `policyKey`), `CompositeEntityExtractor<T>` (`CASCADE` & `PARALLEL_QUORUM` on Virtual Threads), `EntityExtractionBlackboardAgent<T>`.
     - **Async Polyglot Eval Fan-Out (`EvalFanoutBlackboardAgent`):** Fans out on `RESPONSE_COMMITTED` via Virtual Threads to `ragas-eval-agent` (`:8101`) and `deepeval-agent` (`:8102`), merges `evalScorecard` via Lua CAS, and enforces fail-closed `AWAITING_HITL` pauses.
2. **`geo-time-mcp-server` (`:8083`):** Consumes `aiops-context-starter`.
   - **3-Tier Entity Extraction Ensemble (`com.example.geotime.extraction`):** `@Order(1) DeterministicCodeExtractor` (IATA/cloud codes), `@Order(2) GeoToolsCatalogExtractor` (`GeoTimeTools.lookupLocation` + multi-state collision detection), `@Order(3) SpringAiRouteExtractor` (structured LLM over Mem0 + chat history + prior stops), wired into `GeoResolverAgent` (`GeoEntityExtractorEnsembleTest` passing 2/2).
3. **`eval-agents/` & `langfuse/`:** `ragas-eval-agent` (`:8101`), `deepeval-agent` (`:8102`), Bifrost AI Gateway (`http://localhost:18080`), Mem0 (`http://localhost:8888`), Redis (`localhost:6379`), Langfuse v3 (`http://127.0.0.1:3000`), `agentic-edge-proxy` (`http://localhost:18090`).

### 2. Completed 20-Case Stratified Eval Scorecard (`StarterContextQualityEvalTest`)
- **Dataset:** `src/test/resources/evals/context-eval-dataset.json` (20 cases across 4 balanced buckets, `n=5` each).
- **Overall Aggregate (`N=20`):** **`19/20` (`95%` | Mean `0.95 ± 0.10` at 95% CI)**:
  - Bucket 1 (`needle_recall`, `CASE-01`–`05`): `5/5` (`1.00 ± 0.00`)
  - Bucket 2 (`temporal_poisoning`, `CASE-06`–`10`): `5/5` (`1.00 ± 0.00`)
  - Bucket 3 (`ambiguous_hitl_gates`, `CASE-11`–`15`): `4/5` (`0.80 ± 0.39`) — all 4 `STRICT_MUTATION` cases paused at `AWAITING_HITL`; `CASE-13` (`DEFAULT_ADVISORY`) failed closed into `AWAITING_HITL` when an eval container returned HTTP `500` (`0.0 < minRagasFaithfulness`).
  - Bucket 4 (`unanswerable_refusal`, `CASE-16`–`20`): `5/5` (`1.00 ± 0.00`)

### 3. Dev.to Series & Learning / Production Roadmap
- **Article 1:** System Architecture, Context Engineering & Extracting `aiops-context-starter`.
- **Article 2:** Hybrid Entity Extraction, Calibrated-CI 3-Tier Ensemble (`CompositeEntityExtractor<T>`), & HITL Disambiguation.
- **Article 3:** *Event-Driven AI Evals & HITL Flyweights in Java 21: Comparing RAGAS, DeepEval & Langfuse on a Redis Blackboard* (drafted with full 20-case scorecard + `CASE-13` fail-closed analysis).
- **5-Part Study Map (First Principles):** (1) Bifrost & Spring AI basics, (2) OTel & Langfuse tracing, (3) Mem0 & pgvector memory hygiene, (4) Redis Blackboard, Lua CAS & GoF Flyweights, (5) RAGAS & DeepEval LLM-as-a-Judge.
- **Research-Grade Upgrades (Incremental):** (1) Empirical conformal calibration from Langfuse runs, (2) Bayesian log-odds / Dempster–Shafer fusion across extractors, (3) Milvus dense + BM25 hybrid entity linking, (4) Active learning loop (`AWAITING_HITL` resolution -> `Mem0MemoryService`).
- **Remaining Production Gaps:** Fix `agentic-edge-proxy` (`:18090`) Nginx `/realms/` and `/api/` login routes; wire UI `HITL_APPROVED` resume loop; add retry/circuit-breaker around judge container HTTP calls.


When you're ready to push probabilistic entity resolution from "works reliably" to research-grade production maturity, here are four high-leverage improvements you can layer onto aiops-context-starter next:

1. Dynamic Empirical Calibration (Conformal Prediction / Platt Scaling)

Right now, ciLow and ciHigh are static heuristics (conf - 0.10, conf + 0.05).
• The Upgrade: Pull historical precision/recall per extractor from your Langfuse v3 runs (evalRunId) and compute empirical conformal quantiles (or temperature-scaled logprobs).
• Why It Matters: If SpringAiRouteExtractor historically achieves 92% precision when it outputs confidence >= 0.85 on single cities, its calibrated [ciLow, ciHigh] reflects real observed error rates rather than hand-tuned offsets.

2. Log-Odds / Dempster–Shafer Belief Fusion (Instead of Winner-Take-All)

In PARALLEL_QUORUM mode, CompositeEntityExtractor currently picks the single extractor with the highest ciLow.
• The Upgrade: When @Order(2) GeoToolsCatalogExtractor and @Order(3) SpringAiRouteExtractor both resolve "Newark, New Jersey", combine their evidence via Bayesian log-odds pooling (or Dempster–Shafer belief mass) so two independent signals boost ciLow from 0.85 to 0.97—while conflicting evidence (Portland, OR vs. Portland, ME) mathematically widens the uncertainty interval and triggers STRICT_MUTATION.

3. Semantic Entity Linking via Dense + Lexical Hybrid Search (Milvus + BM25)

• The Upgrade: Add a lightweight Milvus dense embedding + BM25 lexical ranker tier between DeterministicCodeExtractor and SpringAiRouteExtractor.
• Why It Matters: Handles noisy typos ("Shibya Stream Hal", "Frankfrt"), local landmarks, and non-US aliases without paying LLM latency or risking Gemini Free Tier 429 limits.

4. Active Learning Loop from HITL Resolutions (AWAITING_HITL → Mem0)

• The Upgrade: Whenever a human operator resolves a NEEDS_DISAMBIGUATION / AWAITING_HITL pause (e.g., confirming "Portland means Portland, Oregon for my billing profile"), automatically write that disambiguation rule back into Mem0MemoryService (as a verified user preference) and optionally index the alias into Milvus.
• Why It Matters: The system never asks the user to disambiguate the same entity twice—turning every HITL pause into permanent institutional memory.