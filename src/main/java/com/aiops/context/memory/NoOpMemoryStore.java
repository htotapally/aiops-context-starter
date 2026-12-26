package com.aiops.context.memory;

import java.util.List;

public class NoOpMemoryStore implements LongTermMemoryStore {

    @Override
    public List<String> searchMemories(String userId, String query, int limit) {
        return List.of();
    }

    @Override
    public List<String> getAllMemories(String userId) {
        return List.of();
    }

    @Override
    public void addConversationTurn(String userId, String userPrompt, String assistantReply) {
        // Intentional no-op fallback when long-term memory is disabled
    }
}
