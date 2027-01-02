package com.aiops.context.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.List;

@ConfigurationProperties(prefix = "aiops")
public class AiopsContextProperties {

    private Mem0 mem0 = new Mem0();
    private Langfuse langfuse = new Langfuse();
    private Blackboard blackboard = new Blackboard();
    private Eval eval = new Eval();

    public Mem0 getMem0() { return mem0; }
    public void setMem0(Mem0 mem0) { this.mem0 = mem0; }

    public Langfuse getLangfuse() { return langfuse; }
    public void setLangfuse(Langfuse langfuse) { this.langfuse = langfuse; }

    public Blackboard getBlackboard() { return blackboard; }
    public void setBlackboard(Blackboard blackboard) { this.blackboard = blackboard; }

    public Eval getEval() { return eval; }
    public void setEval(Eval eval) { this.eval = eval; }

    private Channels channels = new Channels();

    public Channels getChannels() {
        return channels;
    }

    public void setChannels(Channels channels) {
        this.channels = channels;
    }

    public static class Channels {
        private boolean enabled = false;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }
    }
    
    public static class Mem0 {
        private boolean enabled = true;
        private String baseUrl = "http://mem0:8000";
        private int searchLimit = 5;
        private double minScore = 0.35;
        private boolean userOnlyWrites = true;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }

        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }

        public int getSearchLimit() { return searchLimit; }
        public void setSearchLimit(int searchLimit) { this.searchLimit = searchLimit; }

        public double getMinScore() { return minScore; }
        public void setMinScore(double minScore) { this.minScore = minScore; }

        public boolean isUserOnlyWrites() { return userOnlyWrites; }
        public void setUserOnlyWrites(boolean userOnlyWrites) { this.userOnlyWrites = userOnlyWrites; }
    }

    public static class Langfuse {
        private boolean enabled = true;
        private boolean dropSecuritySpans = true;
        private String baseUrl = "http://127.0.0.1:3000";
        private String publicKey;
        private String secretKey;
        private List<String> evalTags = List.of("aiops-context-starter", "ci-eval");
        private List<String> ignoredGetPrefixes = List.of(
                "/api/blackboard/sessions",
                "/actuator",
                "/assets/"
        );

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }

        public boolean isDropSecuritySpans() { return dropSecuritySpans; }
        public void setDropSecuritySpans(boolean dropSecuritySpans) { this.dropSecuritySpans = dropSecuritySpans; }

        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }

        public String getPublicKey() { return publicKey; }
        public void setPublicKey(String publicKey) { this.publicKey = publicKey; }

        public String getSecretKey() { return secretKey; }
        public void setSecretKey(String secretKey) { this.secretKey = secretKey; }

        public List<String> getEvalTags() { return evalTags; }
        public void setEvalTags(List<String> evalTags) { this.evalTags = evalTags; }

        public List<String> getIgnoredGetPrefixes() { return ignoredGetPrefixes; }
        public void setIgnoredGetPrefixes(List<String> ignoredGetPrefixes) { this.ignoredGetPrefixes = ignoredGetPrefixes; }
    }

    public static class Blackboard {
        private boolean enabled = true;
        private boolean workerEnabled = true;
        private String globalStreamKey = "bb:stream:events";
        private String consumerGroup = "aiops-blackboard-workers";
        private String sessionStreamPrefix = "bb:stream:";
        private Duration sessionStreamTtl = Duration.ofHours(1);
        private String stateKeyPrefix = "bb:state:";
        private Duration stateTtl = Duration.ofMinutes(30);
        private int maxCasRetries = 10;
        private List<String> ephemeralSlotKeys = List.of("time", "sightseeing", "synthesis");

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }

        public boolean isWorkerEnabled() { return workerEnabled; }
        public void setWorkerEnabled(boolean workerEnabled) { this.workerEnabled = workerEnabled; }

        public String getGlobalStreamKey() { return globalStreamKey; }
        public void setGlobalStreamKey(String globalStreamKey) { this.globalStreamKey = globalStreamKey; }

        public String getConsumerGroup() { return consumerGroup; }
        public void setConsumerGroup(String consumerGroup) { this.consumerGroup = consumerGroup; }

        public String getSessionStreamPrefix() { return sessionStreamPrefix; }
        public void setSessionStreamPrefix(String sessionStreamPrefix) { this.sessionStreamPrefix = sessionStreamPrefix; }

        public Duration getSessionStreamTtl() { return sessionStreamTtl; }
        public void setSessionStreamTtl(Duration sessionStreamTtl) { this.sessionStreamTtl = sessionStreamTtl; }

        public String getStateKeyPrefix() { return stateKeyPrefix; }
        public void setStateKeyPrefix(String stateKeyPrefix) { this.stateKeyPrefix = stateKeyPrefix; }

        public Duration getStateTtl() { return stateTtl; }
        public void setStateTtl(Duration stateTtl) { this.stateTtl = stateTtl; }

        public int getMaxCasRetries() { return maxCasRetries; }
        public void setMaxCasRetries(int maxCasRetries) { this.maxCasRetries = maxCasRetries; }

        public List<String> getEphemeralSlotKeys() { return ephemeralSlotKeys; }
        public void setEphemeralSlotKeys(List<String> ephemeralSlotKeys) { this.ephemeralSlotKeys = ephemeralSlotKeys; }
    }

    public static class Eval {
        private double semanticThreshold = 0.78;
        private boolean passOnSemanticMatch = false;

        public double getSemanticThreshold() { return semanticThreshold; }
        public void setSemanticThreshold(double semanticThreshold) { this.semanticThreshold = semanticThreshold; }

        public boolean isPassOnSemanticMatch() { return passOnSemanticMatch; }
        public void setPassOnSemanticMatch(boolean passOnSemanticMatch) { this.passOnSemanticMatch = passOnSemanticMatch; }
    }
}
