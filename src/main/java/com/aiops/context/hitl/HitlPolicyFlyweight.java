package com.aiops.context.hitl;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * Intrinsic (immutable, shared) Flyweight state representing a reusable HITL governance policy.
 * Shared across millions of Blackboard events without per-request allocation overhead.
 */
public record HitlPolicyFlyweight(
        String policyKey,
        double minRagasFaithfulness,
        double minDeepEvalFaithfulness,
        double maxDeepEvalHallucination,
        double minEntityConfidence,
        Duration escalationSla,
        List<String> requiredApproverRoles
) {
    /**
     * Extrinsic (per-request / per-Blackboard turn) context passed at evaluation time.
     */
    public record ExtrinsicContext(
            String traceId,
            String sessionId,
            String userId,
            String policyKey,
            double entityConfidence,
            Map<String, Double> evalScores
    ) {}

    public record GateDecision(
            boolean pauseForHitl,
            String policyKey,
            String reason,
            Duration escalationSla,
            List<String> approverRoles
    ) {}

    public GateDecision evaluate(ExtrinsicContext ctx) {
        if (Double.compare(ctx.entityConfidence(), minEntityConfidence) == -1) {
            return new GateDecision(
                    true,
                    policyKey,
                    "Entity confidence %.2f fell below policy floor %.2f"
                            .formatted(ctx.entityConfidence(), minEntityConfidence),
                    escalationSla,
                    requiredApproverRoles
            );
        }

        Map<String, Double> scores = (ctx.evalScores() != null) ? ctx.evalScores() : Map.of();

        Double ragasFaithfulness = scores.get("ragas_faithfulness");
        if (ragasFaithfulness != null && Double.compare(ragasFaithfulness, minRagasFaithfulness) == -1) {
            return new GateDecision(
                    true,
                    policyKey,
                    "RAGAS faithfulness %.3f fell below policy floor %.2f"
                            .formatted(ragasFaithfulness, minRagasFaithfulness),
                    escalationSla,
                    requiredApproverRoles
            );
        }

        Double deepEvalFaithfulness = scores.get("deepeval_faithfulness");
        if (deepEvalFaithfulness != null && Double.compare(deepEvalFaithfulness, minDeepEvalFaithfulness) == -1) {
            return new GateDecision(
                    true,
                    policyKey,
                    "DeepEval faithfulness %.3f fell below policy floor %.2f"
                            .formatted(deepEvalFaithfulness, minDeepEvalFaithfulness),
                    escalationSla,
                    requiredApproverRoles
            );
        }

        Double hallucination = scores.get("deepeval_hallucination");
        if (hallucination != null && Double.compare(hallucination, maxDeepEvalHallucination) == 1) {
            return new GateDecision(
                    true,
                    policyKey,
                    "DeepEval hallucination %.3f exceeded policy ceiling %.2f"
                            .formatted(hallucination, maxDeepEvalHallucination),
                    escalationSla,
                    requiredApproverRoles
            );
        }

        return new GateDecision(false, policyKey, "AUTO_APPROVED", escalationSla, List.of());
    }
}
