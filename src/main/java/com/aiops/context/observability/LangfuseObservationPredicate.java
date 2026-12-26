package com.aiops.context.observability;

import com.aiops.context.config.AiopsContextProperties;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationPredicate;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.server.observation.ServerRequestObservationContext;

public class LangfuseObservationPredicate implements ObservationPredicate {

    private final AiopsContextProperties.Langfuse config;

    public LangfuseObservationPredicate(AiopsContextProperties.Langfuse config) {
        this.config = config;
    }

    @Override
    public boolean test(String name, Observation.Context context) {
        if (config.isDropSecuritySpans() && name != null && name.startsWith("spring.security.")) {
            return false;
        }

        if (context instanceof ServerRequestObservationContext serverCtx) {
            HttpServletRequest request = serverCtx.getCarrier();
            if (request != null) {
                String uri = request.getRequestURI();
                String method = request.getMethod();

                if ("GET".equalsIgnoreCase(method) && uri != null) {
                    if (uri.equals("/") || uri.endsWith(".html") || uri.endsWith(".js")
                            || uri.endsWith(".css") || uri.endsWith(".ico")) {
                        return false;
                    }
                    for (String prefix : config.getIgnoredGetPrefixes()) {
                        if (uri.startsWith(prefix)) {
                            return false;
                        }
                    }
                }
            }
        }
        return true;
    }
}
