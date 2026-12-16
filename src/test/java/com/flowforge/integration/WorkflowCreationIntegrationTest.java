package com.flowforge.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PSQLException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class WorkflowCreationIntegrationTest {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void shouldCreateWorkflowSuccessfully() throws Exception {
        String workflowName = "Order Processing - " + UUID.randomUUID();
        String requestBody = """
                {
                  "name": "%s",
                  "tasks": [
                    {"taskKey": "A", "type": "LOG", "config": {"message": "Validate order"}},
                    {"taskKey": "B", "type": "LOG", "config": {"message": "Process payment"}},
                    {"taskKey": "C", "type": "LOG", "config": {"message": "Reserve inventory"}},
                    {"taskKey": "D", "type": "LOG", "config": {"message": "Send confirmation"}}
                  ],
                  "dependencies": [
                    {"from": "A", "to": "B"}, {"from": "A", "to": "C"},
                    {"from": "B", "to": "D"}, {"from": "C", "to": "D"}
                  ]
                }
                """.formatted(workflowName);

        var result = mockMvc.perform(post("/api/v1/workflows")
                        .contentType("application/json")
                        .content(requestBody))
                .andExpect(status().isCreated())
                .andExpect(header().exists("Location"))
                .andExpect(jsonPath("$.workflowId").isNotEmpty())
                .andExpect(jsonPath("$.name").value(workflowName))
                .andExpect(jsonPath("$.version").value(1))
                .andExpect(jsonPath("$.taskCount").value(4))
                .andExpect(jsonPath("$.dependencyCount").value(4))
                .andReturn();

        var response = objectMapper.readTree(result.getResponse().getContentAsString());
        UUID workflowId = UUID.fromString(response.get("workflowId").asText());
        assertThat(result.getResponse().getHeader("Location"))
                .isEqualTo("/api/v1/workflows/" + workflowId);

        Integer workflowCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM workflows WHERE id = ? AND name = ? AND current_version = 1 AND enabled = true",
                Integer.class, workflowId, workflowName
        );
        assertThat(workflowCount).isEqualTo(1);

        var versions = jdbcTemplate.queryForList(
                "SELECT id, version, published_at FROM workflow_versions WHERE workflow_id = ?", workflowId
        );
        assertThat(versions).hasSize(1);
        assertThat(versions.getFirst().get("version")).isEqualTo(1);
        assertThat(versions.getFirst().get("published_at")).isNotNull();
        UUID versionId = (UUID) versions.getFirst().get("id");

        var tasks = jdbcTemplate.queryForList(
                """
                SELECT task_key, task_name, task_type, config::text AS config,
                       max_retries, backoff_ms, timeout_seconds
                FROM workflow_tasks WHERE workflow_version_id = ? ORDER BY task_key
                """, versionId
        );
        assertThat(tasks).hasSize(4);
        Map<String, String> messages = Map.of(
                "A", "Validate order", "B", "Process payment",
                "C", "Reserve inventory", "D", "Send confirmation"
        );
        assertThat(tasks).extracting(row -> row.get("task_key")).containsExactly("A", "B", "C", "D");
        for (var task : tasks) {
            String key = (String) task.get("task_key");
            assertThat(task.get("task_name")).isEqualTo(key);
            assertThat(task.get("task_type")).isEqualTo("LOG");
            assertThat(objectMapper.readTree((String) task.get("config")))
                    .isEqualTo(objectMapper.createObjectNode().put("message", messages.get(key)));
            assertThat(task.get("max_retries")).isEqualTo(3);
            assertThat(task.get("backoff_ms")).isEqualTo(1000L);
            assertThat(task.get("timeout_seconds")).isEqualTo(60);
        }

        var edges = jdbcTemplate.queryForList(
                """
                SELECT source.task_key || '->' || destination.task_key
                FROM task_edges edge
                JOIN workflow_tasks source ON edge.from_task_id = source.id
                JOIN workflow_tasks destination ON edge.to_task_id = destination.id
                WHERE edge.workflow_version_id = ?
                """, String.class, versionId
        );
        assertThat(edges).containsExactlyInAnyOrder("A->B", "A->C", "B->D", "C->D");
    }
    @Test
    void shouldRejectDuplicateWorkflowName() throws Exception {
        String name = uniqueWorkflowName("Duplicate Workflow");
        String request = validWorkflowRequest(name);
        createWorkflow(request).andExpect(status().isCreated());
        assertThat(countWorkflowsByName(name)).isEqualTo(1);
        createWorkflow(request).andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.error").value("Conflict"))
                .andExpect(jsonPath("$.message").value("A workflow with this name already exists."))
                .andExpect(jsonPath("$.timestamp").isNotEmpty())
                .andExpect(jsonPath("$.details").isEmpty());
        assertThat(countWorkflowsByName(name)).isEqualTo(1);
    }

    @Test
    void shouldRejectCyclicDag() throws Exception {
        String name = uniqueWorkflowName("Cycle");
        String request = """
                {"name":"%s","tasks":[{"taskKey":"A","type":"LOG"},{"taskKey":"B","type":"LOG"},{"taskKey":"C","type":"LOG"}],
                 "dependencies":[{"from":"A","to":"B"},{"from":"B","to":"C"},{"from":"C","to":"A"}]}
                """.formatted(name);
        assertBadRequest(request, "Workflow contains a cycle; topological ordering is impossible.");
        assertThat(countWorkflowsByName(name)).isZero();
    }

    @Test
    void shouldRejectMissingDependencyEndpoint() throws Exception {
        String name = uniqueWorkflowName("Missing endpoint");
        String request = """
                {"name":"%s","tasks":[{"taskKey":"A","type":"LOG"},{"taskKey":"B","type":"LOG"}],
                 "dependencies":[{"from":"A","to":"C"}]}
                """.formatted(name);
        assertBadRequest(request, "Dependency target 'C' does not match a task.");
        assertThat(countWorkflowsByName(name)).isZero();
    }

    @Test
    void shouldRejectUnsupportedTaskType() throws Exception {
        String name = uniqueWorkflowName("Unsupported type");
        String request = """
                {"name":"%s","tasks":[{"taskKey":"A","type":"EMAIL","config":{}}],"dependencies":[]}
                """.formatted(name);
        assertBadRequest(request, "Unsupported task type 'EMAIL' for task 'A'.");
        assertThat(countWorkflowsByName(name)).isZero();
    }

    @Test
    void shouldRejectInvalidTaskConfiguration() throws Exception {
        String name = uniqueWorkflowName("Invalid config");
        String request = """
                {"name":"%s","tasks":[{"taskKey":"A","type":"LOG","config":["invalid","configuration"]}],"dependencies":[]}
                """.formatted(name);
        assertBadRequest(request, "Configuration for task 'A' must be a JSON object.");
        assertThat(countWorkflowsByName(name)).isZero();
    }

    @Test
    void shouldRejectInvalidRequestFields() throws Exception {
        createWorkflow("{\"name\":\"\",\"tasks\":[],\"dependencies\":[]}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.error").value("Bad Request"))
                .andExpect(jsonPath("$.message").value("Request validation failed."))
                .andExpect(jsonPath("$.timestamp").isNotEmpty())
                .andExpect(jsonPath("$.details", containsInAnyOrder(
                        "name: Workflow name must not be blank",
                        "tasks: A workflow must contain at least one task")));
        assertThat(countWorkflowsByName("")).isZero();
    }

    @Test
    void shouldRejectMalformedJson() throws Exception {
        String name = uniqueWorkflowName("Malformed JSON");
        String request = "{\"name\":\"" + name + "\",\"tasks\":[],\"dependencies\":[]";
        assertBadRequest(request, "Request body is missing, malformed, or contains invalid JSON values.");
        assertThat(countWorkflowsByName(name)).isZero();
    }

    @Test
    void shouldRollbackWorkflowCreationWhenPublicationFails() throws Exception {
        String workflowName = uniqueWorkflowName("Rollback Test");
        String requestBody = """
                {"name":"%s","tasks":[
                  {"taskKey":"A","type":"LOG","config":{"message":"First task"}},
                  {"taskKey":"B","type":"LOG","config":{"message":"Second task"}}
                ],"dependencies":[{"from":"A","to":"B"}]}
                """.formatted(workflowName);
        var countsBefore = definitionTableCounts();

        try {
            installPublicationFailureTrigger();
            var result = createWorkflow(requestBody)
                    .andExpect(status().isInternalServerError())
                    .andExpect(jsonPath("$.status").value(500))
                    .andExpect(jsonPath("$.error").value("Internal Server Error"))
                    .andExpect(jsonPath("$.message").value("An unexpected error occurred."))
                    .andExpect(jsonPath("$.timestamp").isNotEmpty())
                    .andExpect(jsonPath("$.details").isEmpty())
                    .andReturn();

            assertThat(result.getResolvedException()).isNotNull()
                    .hasStackTraceContaining("Intentional publication failure for rollback test");
            assertThat(countWorkflowsByName(workflowName)).isZero();
            assertThat(definitionTableCounts()).isEqualTo(countsBefore);
        } finally {
            removePublicationFailureTrigger();
        }
    }

    private Map<String, Long> definitionTableCounts() {
        return Map.of(
                "workflows", jdbcTemplate.queryForObject("SELECT COUNT(*) FROM workflows", Long.class),
                "workflow_versions", jdbcTemplate.queryForObject("SELECT COUNT(*) FROM workflow_versions", Long.class),
                "workflow_tasks", jdbcTemplate.queryForObject("SELECT COUNT(*) FROM workflow_tasks", Long.class),
                "task_edges", jdbcTemplate.queryForObject("SELECT COUNT(*) FROM task_edges", Long.class)
        );
    }

    private void installPublicationFailureTrigger() {
        jdbcTemplate.execute("""
                CREATE FUNCTION test_fail_workflow_publication()
                RETURNS TRIGGER AS $$
                BEGIN
                    IF OLD.published_at IS NULL AND NEW.published_at IS NOT NULL
                       AND EXISTS (SELECT 1 FROM workflows WHERE id = NEW.workflow_id AND name LIKE 'Rollback Test - %')
                    THEN
                        RAISE EXCEPTION 'Intentional publication failure for rollback test';
                    END IF;
                    RETURN NEW;
                END;
                $$ LANGUAGE plpgsql
                """);
        jdbcTemplate.execute("""
                CREATE TRIGGER test_publication_failure BEFORE UPDATE ON workflow_versions
                FOR EACH ROW EXECUTE FUNCTION test_fail_workflow_publication()
                """);
    }

    private void removePublicationFailureTrigger() {
        jdbcTemplate.execute("DROP TRIGGER IF EXISTS test_publication_failure ON workflow_versions");
        jdbcTemplate.execute("DROP FUNCTION IF EXISTS test_fail_workflow_publication()");
    }

    @Test
    void shouldPreventModificationOfPublishedWorkflowVersion() throws Exception {
        var workflow = createPublishedWorkflow();
        assertImmutable(() -> jdbcTemplate.update(
                "UPDATE workflow_versions SET cron_expr = '0 0 * * * *' WHERE id = ?", workflow.versionId()),
                "Published workflow versions cannot be modified or deleted");
        assertImmutable(() -> jdbcTemplate.update(
                "DELETE FROM workflow_versions WHERE id = ?", workflow.versionId()),
                "Published workflow versions cannot be modified or deleted");

        var version = jdbcTemplate.queryForMap(
                "SELECT cron_expr, published_at FROM workflow_versions WHERE id = ?", workflow.versionId());
        assertThat(version.get("cron_expr")).isNull();
        assertThat(version.get("published_at")).isNotNull();
    }

    @Test
    void shouldPreventModificationOfPublishedWorkflowTasks() throws Exception {
        var workflow = createPublishedWorkflow();
        String message = "Tasks and edges of a published version are immutable";
        assertImmutable(() -> jdbcTemplate.update("""
                INSERT INTO workflow_tasks (workflow_version_id, id, task_key, task_name, task_type, config)
                VALUES (?, ?, 'C', 'C', 'LOG', '{}'::jsonb)
                """, workflow.versionId(), UUID.randomUUID()), message);
        assertImmutable(() -> jdbcTemplate.update(
                "UPDATE workflow_tasks SET task_name = 'Modified Task' WHERE id = ?", workflow.taskAId()), message);
        assertImmutable(() -> jdbcTemplate.update(
                "DELETE FROM workflow_tasks WHERE id = ?", workflow.taskAId()), message);

        var tasks = jdbcTemplate.queryForList("""
                SELECT id, task_key, task_name, config::text AS config
                FROM workflow_tasks WHERE workflow_version_id = ? ORDER BY task_key
                """, workflow.versionId());
        assertThat(tasks).hasSize(2);
        assertThat(tasks.get(0).get("id")).isEqualTo(workflow.taskAId());
        assertThat(tasks.get(1).get("id")).isEqualTo(workflow.taskBId());
        for (int i = 0; i < tasks.size(); i++) {
            String key = i == 0 ? "A" : "B";
            assertThat(tasks.get(i).get("task_key")).isEqualTo(key);
            assertThat(tasks.get(i).get("task_name")).isEqualTo(key);
            assertThat(objectMapper.readTree((String) tasks.get(i).get("config")))
                    .isEqualTo(objectMapper.createObjectNode());
        }
    }

    @Test
    void shouldPreventModificationOfPublishedWorkflowEdges() throws Exception {
        var workflow = createPublishedWorkflow();
        String message = "Tasks and edges of a published version are immutable";
        assertImmutable(() -> jdbcTemplate.update(
                "INSERT INTO task_edges (workflow_version_id, from_task_id, to_task_id) VALUES (?, ?, ?)",
                workflow.versionId(), workflow.taskBId(), workflow.taskAId()), message);
        assertImmutable(() -> jdbcTemplate.update("""
                UPDATE task_edges SET from_task_id = ?, to_task_id = ?
                WHERE workflow_version_id = ? AND from_task_id = ? AND to_task_id = ?
                """, workflow.taskBId(), workflow.taskAId(), workflow.versionId(), workflow.taskAId(), workflow.taskBId()), message);
        assertImmutable(() -> jdbcTemplate.update("""
                DELETE FROM task_edges WHERE workflow_version_id = ? AND from_task_id = ? AND to_task_id = ?
                """, workflow.versionId(), workflow.taskAId(), workflow.taskBId()), message);

        var edges = jdbcTemplate.queryForList(
                "SELECT from_task_id, to_task_id FROM task_edges WHERE workflow_version_id = ?", workflow.versionId());
        assertThat(edges).hasSize(1);
        assertThat(edges.getFirst().get("from_task_id")).isEqualTo(workflow.taskAId());
        assertThat(edges.getFirst().get("to_task_id")).isEqualTo(workflow.taskBId());
    }

    private void assertImmutable(org.assertj.core.api.ThrowableAssert.ThrowingCallable operation, String message) {
        assertThatThrownBy(operation).isInstanceOf(DataAccessException.class)
                .hasRootCauseInstanceOf(PSQLException.class).hasStackTraceContaining(message);
    }

    private PublishedWorkflow createPublishedWorkflow() throws Exception {
        String request = """
                {"name":"%s","tasks":[{"taskKey":"A","type":"LOG"},{"taskKey":"B","type":"LOG"}],
                 "dependencies":[{"from":"A","to":"B"}]}
                """.formatted(uniqueWorkflowName("Immutability Test"));
        var result = createWorkflow(request).andExpect(status().isCreated()).andReturn();
        UUID workflowId = UUID.fromString(objectMapper.readTree(result.getResponse().getContentAsString())
                .get("workflowId").asText());
        UUID versionId = jdbcTemplate.queryForObject("""
                SELECT id FROM workflow_versions WHERE workflow_id = ? AND version = 1 AND published_at IS NOT NULL
                """, UUID.class, workflowId);
        UUID taskAId = jdbcTemplate.queryForObject(
                "SELECT id FROM workflow_tasks WHERE workflow_version_id = ? AND task_key = 'A'", UUID.class, versionId);
        UUID taskBId = jdbcTemplate.queryForObject(
                "SELECT id FROM workflow_tasks WHERE workflow_version_id = ? AND task_key = 'B'", UUID.class, versionId);
        return new PublishedWorkflow(workflowId, versionId, taskAId, taskBId);
    }

    private record PublishedWorkflow(UUID workflowId, UUID versionId, UUID taskAId, UUID taskBId) {
    }

    private void assertBadRequest(String request, String message) throws Exception {
        createWorkflow(request).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.error").value("Bad Request"))
                .andExpect(jsonPath("$.message").value(message))
                .andExpect(jsonPath("$.timestamp").isNotEmpty())
                .andExpect(jsonPath("$.details").isEmpty());
    }

    private ResultActions createWorkflow(String requestBody) throws Exception {
        return mockMvc.perform(post("/api/v1/workflows")
                .contentType(MediaType.APPLICATION_JSON).content(requestBody));
    }

    private int countWorkflowsByName(String workflowName) {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM workflows WHERE name = ?", Integer.class, workflowName);
    }

    private String uniqueWorkflowName(String prefix) {
        return prefix + " - " + UUID.randomUUID();
    }

    private String validWorkflowRequest(String workflowName) {
        return """
                {"name":"%s","tasks":[{"taskKey":"A","type":"LOG","config":{"message":"Test task"}}],"dependencies":[]}
                """.formatted(workflowName);
    }
}
