package com.aiops.context.memory;

import com.aiops.context.config.AiopsContextProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class Mem0MemoryServiceTest {

    private Mem0MemoryService memoryService;
    private MockRestServiceServer mockServer;

    @BeforeEach
    void setUp() {
        AiopsContextProperties.Mem0 config = new AiopsContextProperties.Mem0();
        config.setBaseUrl("http://mem0-test:8000");
        config.setSearchLimit(2);
        config.setMinScore(0.35);
        config.setUserOnlyWrites(true);

        RestClient.Builder builder = RestClient.builder().baseUrl(config.getBaseUrl());
        mockServer = MockRestServiceServer.bindTo(builder).build();

        memoryService = new Mem0MemoryService(config);
        ReflectionTestUtils.setField(memoryService, "restClient", builder.build());
    }

    @Test
    void searchMemories_enforcesMinScoreCutoffAndTopKLimit() {
        String payload = """
                {
                  "results": [
                    {"memory": "User lives in Atlanta, Georgia", "score": 0.89},
                    {"memory": "User prefers quiet local coffee shops", "score": 0.42},
                    {"memory": "User asked about Seattle weather last year", "score": 0.34},
                    {"memory": "Unrelated low-score noise", "score": 0.12}
                  ]
                }
                """;

        mockServer.expect(requestTo("http://mem0-test:8000/search"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.filters.user_id").value("alice"))
                .andRespond(withSuccess(payload, MediaType.APPLICATION_JSON));

        List<String> results = memoryService.searchMemories("alice", "coffee near home", 5);

        assertThat(results).containsExactly(
                "User lives in Atlanta, Georgia",
                "User prefers quiet local coffee shops"
        );
        mockServer.verify();
    }

    @Test
    void addConversationTurn_stripsAssistantReplyWhenUserOnlyWritesEnabled() {
        mockServer.expect(requestTo("http://mem0-test:8000/memories"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.user_id").value("alice"))
                .andExpect(jsonPath("$.messages.length()").value(1))
                .andExpect(jsonPath("$.messages[0].role").value("user"))
                .andExpect(jsonPath("$.messages[0].content").value("I am staying in Atlanta"))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

        memoryService.addConversationTurn(
                "alice",
                "I am staying in Atlanta",
                "Here is a 500-word itinerary from Atlanta to Boston..."
        );

        mockServer.verify();
    }

    @Test
    void noOpMemoryStore_returnsEmptyAndIgnoresWrites() {
        LongTermMemoryStore noOp = new NoOpMemoryStore();
        noOp.addConversationTurn("alice", "hello", "world");
        assertThat(noOp.searchMemories("alice", "hello", 5)).isEmpty();
        assertThat(noOp.getAllMemories("alice")).isEmpty();
    }
}
