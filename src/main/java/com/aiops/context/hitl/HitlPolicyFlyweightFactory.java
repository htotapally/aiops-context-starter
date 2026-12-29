package com.aiops.context.hitl;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class HitlPolicyFlyweightFactory {

    private final Map<String, HitlPolicyFlyweight> pool = new ConcurrentHashMap<>();

    public HitlPolicyFlyweightFactory() {
        register(new HitlPolicyFlyweight(
                "DEFAULT_ADVISORY",
                0.30, 0.75, 0.85, 0.70,
                Duration.ofMinutes(15),
                List.of("ROLE_AIOPS_OPERATOR")
        ));
        register(new HitlPolicyFlyweight(
                "STRICT_MUTATION",
                0.80, 0.90, 0.20, 0.90,
                Duration.ofMinutes(5),
                List.of("ROLE_SRE_LEAD", "ROLE_SECURITY_APPROVER")
        ));
    }

    public void register(HitlPolicyFlyweight flyweight) {
        pool.put(flyweight.policyKey(), flyweight);
    }

    public HitlPolicyFlyweight getPolicy(String policyKey) {
        if (policyKey == null || policyKey.isBlank()) {
            return pool.get("DEFAULT_ADVISORY");
        }
        return pool.getOrDefault(policyKey, pool.get("DEFAULT_ADVISORY"));
    }

    public int poolSize() {
        return pool.size();
    }
}
