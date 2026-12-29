package com.aiops.context.extraction;

import com.aiops.context.memory.Mem0MemoryService.ScoredMemory;

import java.util.List;
import java.util.Map;

public interface EntityExtractor<T> {

    default String name() {
        return getClass().getSimpleName();
    }

    ExtractionResult<T> extract(
            String query,
            List<ScoredMemory> memories,
            Map<String, Object> currentSlots
    );
}
