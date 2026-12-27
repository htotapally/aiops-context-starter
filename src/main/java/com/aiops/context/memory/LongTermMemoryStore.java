package com.aiops.context.memory;

import java.util.List;

public interface LongTermMemoryStore {

    List<String> searchMemories(String userId, String query, int limit);

    List<String> getAllMemories(String userId);

    void addConversationTurn(String userId, String userPrompt, String assistantReply);
    
    default void deleteUserMemories(String userId) {}
}
