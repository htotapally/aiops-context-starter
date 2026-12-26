package com.aiops.context.blackboard.agent;

import com.aiops.context.blackboard.model.BlackboardEvent;

public interface BlackboardAgent {
    String agentName();
    boolean supportsEventType(String eventType);
    void onEvent(BlackboardEvent event);
}
