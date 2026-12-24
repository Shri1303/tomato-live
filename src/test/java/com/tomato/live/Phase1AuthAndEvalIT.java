package com.tomato.live;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfig.class)
@TestPropertySource(properties = "tomato.eval.hooks-enabled=true")
class Phase1AuthAndEvalIT {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void evalActorsCreatesValidTokensAndRoleGuardsEnforceAccess() throws Exception {
        String payload = """
                {
                  "riders": 2,
                  "restaurants": 1,
                  "customers": 1,
                  "near": {"lat": 19.0760, "lng": 72.8777},
                  "rider_capacity": 3
                }
                """;

        MvcResult result = mockMvc.perform(post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.riders.length()").value(2))
                .andExpect(jsonPath("$.riders[0].capacity").value(3))
                .andExpect(jsonPath("$.restaurants.length()").value(1))
                .andExpect(jsonPath("$.customers.length()").value(1))
                .andReturn();

        JsonNode root = objectMapper.readTree(result.getResponse().getContentAsString());
        String riderToken = root.get("riders").get(0).get("token").asText();
        String riderId = root.get("riders").get(0).get("id").asText();
        String customerToken = root.get("customers").get(0).get("token").asText();

        assertThat(riderToken).isNotBlank();

        // Valid rider token accesses /api/auth/me and rider-only endpoint
        mockMvc.perform(get("/api/auth/me")
                        .header("Authorization", "Bearer " + riderToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(riderId))
                .andExpect(jsonPath("$.role").value("RIDER"));

        mockMvc.perform(get("/api/auth/rider-check")
                        .header("Authorization", "Bearer " + riderToken))
                .andExpect(status().isOk());

        // Customer token rejected with unified ProblemDetail 403 on rider-only endpoint
        mockMvc.perform(get("/api/auth/rider-check")
                        .header("Authorization", "Bearer " + customerToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"))
                .andExpect(jsonPath("$.timestamp").isNotEmpty());
    }

    @Test
    void missingTokenReturnsUnifiedUnauthorizedProblemDetail() throws Exception {
        mockMvc.perform(get("/api/auth/me"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"))
                .andExpect(jsonPath("$.status").value(401));
    }

    @Test
    void invalidEvalRequestReturnsStructuredValidationProblemDetail() throws Exception {
        String invalidPayload = """
                {
                  "riders": -1,
                  "near": {"lat": 120.0, "lng": 72.8777}
                }
                """;

        mockMvc.perform(post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(invalidPayload))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.errors.riders").isNotEmpty())
                .andExpect(jsonPath("$.errors['near.lat']").isNotEmpty());
    }

    @Test
    void openApiDocsArePubliclyAccessible() throws Exception {
        mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.info.title").value("Tomato Live API"));

        mockMvc.perform(get("/docs"))
                .andExpect(status().is3xxRedirection());
    }
}
