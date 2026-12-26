package com.aiops.context.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

@ConfigurationProperties(prefix = "aiops")
public class AiopsContextProperties {

    private Mem0 mem0 = new Mem0();
    private Langfuse langfuse = new Langfuse();

    public Mem0 getMem0() { return mem0; }
    public void setMem0(Mem0 mem0) { this.mem0 = mem0; }

    public Langfuse getLangfuse() { return langfuse; }
    public void setLangfuse(Langfuse langfuse) { this.langfuse = langfuse; }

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
        private List<String> ignoredGetPrefixes = List.of(
                "/api/blackboard/sessions",
                "/actuator",
                "/assets/"
        );

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }

        public boolean isDropSecuritySpans() { return dropSecuritySpans; }
        public void setDropSecuritySpans(boolean dropSecuritySpans) { this.dropSecuritySpans = dropSecuritySpans; }

        public List<String> getIgnoredGetPrefixes() { return ignoredGetPrefixes; }
        public void setIgnoredGetPrefixes(List<String> ignoredGetPrefixes) { this.ignoredGetPrefixes = ignoredGetPrefixes; }
    }
}
