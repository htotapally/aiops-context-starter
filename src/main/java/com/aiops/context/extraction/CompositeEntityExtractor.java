package com.aiops.context.extraction;

import com.aiops.context.memory.Mem0MemoryService.ScoredMemory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

public class CompositeEntityExtractor<T> implements EntityExtractor<T> {

    public enum Mode {
        CASCADE,
        PARALLEL_QUORUM
    }

    private final List<EntityExtractor<T>> extractors;
    private final Mode mode;
    private final double fastPathCiFloor;

    public CompositeEntityExtractor(List<EntityExtractor<T>> extractors) {
        this(extractors, Mode.CASCADE, 0.88);
    }

    public CompositeEntityExtractor(List<EntityExtractor<T>> extractors, Mode mode, double fastPathCiFloor) {
        if (extractors == null || extractors.isEmpty()) {
            throw new IllegalArgumentException("At least one EntityExtractor must be provided");
        }
        this.extractors = List.copyOf(extractors);
        this.mode = mode;
        this.fastPathCiFloor = fastPathCiFloor;
    }

    @Override
    public String name() {
        return "CompositeEntityExtractor(" + mode.name() + ")";
    }

    @Override
    public ExtractionResult<T> extract(
            String query,
            List<ScoredMemory> memories,
            Map<String, Object> currentSlots
    ) {
        return mode == Mode.CASCADE
                ? extractCascade(query, memories, currentSlots)
                : extractParallelQuorum(query, memories, currentSlots);
    }

    private ExtractionResult<T> extractCascade(
            String query,
            List<ScoredMemory> memories,
            Map<String, Object> currentSlots
    ) {
        List<ExtractionResult<T>> results = new ArrayList<>();
        for (EntityExtractor<T> extractor : extractors) {
            ExtractionResult<T> res = extractor.extract(query, memories, currentSlots);
            results.add(res);
            if (!res.ambiguous() && res.ciLow() >= fastPathCiFloor && res.entities() != null) {
                return res;
            }
        }
        return selectBestByCalibratedCi(results, false);
    }

    private ExtractionResult<T> extractParallelQuorum(
            String query,
            List<ScoredMemory> memories,
            Map<String, Object> currentSlots
    ) {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Callable<ExtractionResult<T>>> tasks = extractors.stream()
                    .map(ext -> (Callable<ExtractionResult<T>>) () -> ext.extract(query, memories, currentSlots))
                    .toList();

            List<Future<ExtractionResult<T>>> futures = executor.invokeAll(tasks);
            List<ExtractionResult<T>> results = new ArrayList<>(futures.size());
            for (Future<ExtractionResult<T>> future : futures) {
                results.add(future.get());
            }
            return selectBestByCalibratedCi(results, true);
        } catch (Exception ex) {
            throw new IllegalStateException("Parallel quorum entity extraction failed", ex);
        }
    }

    private ExtractionResult<T> selectBestByCalibratedCi(
            List<ExtractionResult<T>> results,
            boolean enforceQuorumAgreement
    ) {
        ExtractionResult<T> winner = results.stream()
                .max(Comparator.<ExtractionResult<T>>comparingDouble(ExtractionResult::ciLow)
                        .thenComparingDouble(ExtractionResult::confidence))
                .orElseThrow();

        if (!enforceQuorumAgreement || results.size() < 2) {
            return winner;
        }

        List<ExtractionResult<T>> nonNullPredictions = results.stream()
                .filter(r -> r.entities() != null && r.ciLow() >= 0.50)
                .toList();

        long distinctPredictions = nonNullPredictions.stream()
                .map(ExtractionResult::entities)
                .distinct()
                .count();

        if (distinctPredictions > 1) {
            Set<String> mergedCandidates = new LinkedHashSet<>(winner.candidateLabels());
            nonNullPredictions.forEach(r -> mergedCandidates.add(
                    r.extractorName() + ":" + Objects.toString(r.entities())
            ));

            return ExtractionResult.ambiguous(
                    name(),
                    winner.entities(),
                    winner.confidence(),
                    winner.ciLow(),
                    winner.ciHigh(),
                    List.copyOf(mergedCandidates),
                    "STRICT_MUTATION"
            );
        }

        return winner;
    }
}
