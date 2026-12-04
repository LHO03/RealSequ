package com.docversion.ai;

import com.docversion.ai.api.*;
import com.docversion.ai.http.RemoteAiAnalyzer;
import com.docversion.ai.text.TextCoordinates;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class RemoteAiAnalyzerTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private HttpServer server;
    private ExecutorService executor;
    private URI baseUri;
    private volatile String response;
    private volatile int responseStatus;
    private volatile String contentType;
    private volatile long delayMillis;
    private volatile Map<?, ?> received;
    private volatile String receivedMethod;
    private final AtomicInteger calls = new AtomicInteger();
    private AiAnalysisRequest request;

    @BeforeEach void start() throws IOException {
        String text = "😀 전화 010-1234-5678";
        request = new AiAnalysisRequest("1", "request-1", "content-1", TextCoordinates.sha256(text), text, "FULL");
        response = JSON.writeValueAsString(validResponse());
        responseStatus = 200;
        contentType = "application/json; charset=utf-8";
        delayMillis = 0;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        executor = Executors.newCachedThreadPool();
        server.setExecutor(executor);
        server.createContext("/v1/analyze", exchange -> {
            calls.incrementAndGet();
            receivedMethod = exchange.getRequestMethod();
            received = JSON.readValue(exchange.getRequestBody(), Map.class);
            try {
                if (delayMillis > 0) Thread.sleep(delayMillis);
                byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", contentType);
                exchange.sendResponseHeaders(responseStatus, bytes.length);
                exchange.getResponseBody().write(bytes);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException ignored) {
                // Expected when the client's deadline expired before this fake server replied.
            } finally { exchange.close(); }
        });
        server.createContext("/health", exchange -> {
            receivedMethod = exchange.getRequestMethod();
            byte[] bytes = "{\"status\":\"ready\",\"model\":null}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        baseUri = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    @AfterEach void stop() {
        server.stop(0);
        executor.shutdownNow();
    }

    private AiAnalysisResult validResponse() {
        int count = request.text().codePointCount(0, request.text().length());
        int start = TextCoordinates.utf16ToCodePoint(request.text(), request.text().indexOf("010"));
        return new AiAnalysisResult("1", request.requestId(), request.textSha256(), "COMPLETED",
                "UNICODE_CODE_POINT", new AiCoverage(true, count, count, 2),
                new AiModelInfo("test/base", "a".repeat(40), "b".repeat(64), .5, "test-tokenizer-1"),
                List.of(new AiFinding("PHONE", start, count, .95)), null);
    }

    private RemoteAiAnalyzer client() { return new RemoteAiAnalyzer(baseUri, Duration.ofSeconds(1), Duration.ofSeconds(3)); }

    @Test void sendsUnmodifiedTextAndAcceptsCodePointSpans() {
        try (RemoteAiAnalyzer client = client()) {
            AiAnalysisResult result = client.analyze(request);
            assertEquals("COMPLETED", result.status());
            assertEquals("POST", receivedMethod);
            assertEquals(request.text(), received.get("text"));
            assertEquals(request.textSha256(), received.get("textSha256"));
            AiFinding found = result.findings().getFirst();
            assertEquals("010-1234-5678", TextCoordinates.substringByCodePoints(request.text(), found.start(), found.end()));
            assertEquals("***", TextCoordinates.maskedValue(request.text(), found.start(), found.end()));
            assertEquals(2, result.coverage().windows());
        }
    }

    @Test void acceptsAllContextualModelFindingTypes() throws IOException {
        List<String> types = List.of("NAME", "PHONE", "EMAIL", "ADDRESS", "URL", "RRN");
        Map<String,Object> body = body();
        List<Map<String,Object>> findings = new ArrayList<>();
        for (int i = 0; i < types.size(); i++) findings.add(finding(types.get(i), i + 1, i + 2, .9));
        body.put("findings", findings);
        response = JSON.writeValueAsString(body);
        try (RemoteAiAnalyzer client = client()) {
            AiAnalysisResult result = client.analyze(request);
            assertEquals("COMPLETED", result.status());
            assertEquals(types, result.findings().stream().map(AiFinding::type).toList());
        }
    }

    @Test void healthUsesGetAndRetainsLoadingNullMetadata() {
        try (RemoteAiAnalyzer client = client()) {
            Map<String, Object> health = client.health();
            assertEquals("GET", receivedMethod);
            assertEquals("ready", health.get("status"));
            assertTrue(health.containsKey("model"));
            assertNull(health.get("model"));
        }
    }

    @Test void rejectsMismatchedIdentityHashSchemaAndCoordinates() throws IOException {
        try (RemoteAiAnalyzer client = client()) {
            for (String field : List.of("schemaVersion", "requestId", "textSha256", "coordinateSystem")) {
                Map<String, Object> body = body();
                body.put(field, "wrong");
                response = JSON.writeValueAsString(body);
                assertInvalid(client.analyze(request));
            }
        }
    }

    @Test void rejectsMalformedOffsetsConfidenceTypesAndDuplicates() throws IOException {
        List<Map<String, Object>> invalid = new ArrayList<>();
        invalid.add(finding("PHONE", -1, 8, .9));
        invalid.add(finding("PHONE", 8, 8, .9));
        invalid.add(finding("PHONE", 8, 1000, .9));
        invalid.add(finding("PHONE", 1, 2, -0.1));
        invalid.add(finding("PHONE", 1, 2, 1.1));
        invalid.add(finding("OTHER", 1, 2, .9));
        Map<String, Object> nullType = finding("PHONE", 1, 2, .9);
        nullType.put("type", null);
        invalid.add(nullType);
        Map<String, Object> fractionalOffset = finding("PHONE", 1, 2, .9);
        fractionalOffset.put("start", 1.5);
        invalid.add(fractionalOffset);
        Map<String, Object> coercedConfidence = finding("PHONE", 1, 2, .9);
        coercedConfidence.put("confidence", "0.9");
        invalid.add(coercedConfidence);
        try (RemoteAiAnalyzer client = client()) {
            for (Map<String, Object> finding : invalid) {
                Map<String, Object> body = body();
                body.put("findings", List.of(finding));
                response = JSON.writeValueAsString(body);
                assertInvalid(client.analyze(request));
            }
            Map<String, Object> body = body();
            body.put("findings", List.of(finding("PHONE", 1, 2, .9), finding("PHONE", 1, 2, .9)));
            response = JSON.writeValueAsString(body);
            assertInvalid(client.analyze(request));
        }
    }

    @Test void rejectsBadCoverageMissingMetadataAndInconsistentSuccess() throws IOException {
        List<Consumer<Map<String, Object>>> changes = List.of(
                b -> b.put("coverage", Map.of("complete", true, "processedCharacters", 1, "totalCharacters", 1, "windows", 1)),
                b -> b.put("coverage", Map.of("complete", true, "processedCharacters", 0,
                        "totalCharacters", request.text().codePointCount(0, request.text().length()), "windows", 1)),
                b -> b.put("coverage", null), b -> b.put("model", null), b -> b.put("findings", null),
                b -> b.put("status", null), b -> b.put("error", Map.of("code", "ERROR", "message", "bad")),
                b -> b.put("rawText", request.text()), b -> b.remove("findings"));
        try (RemoteAiAnalyzer client = client()) {
            for (Consumer<Map<String, Object>> change : changes) {
                Map<String, Object> body = body();
                change.accept(body);
                response = JSON.writeValueAsString(body);
                assertInvalid(client.analyze(request));
            }
        }
    }

    @Test void rejectsInvalidModelProvenanceAndNonfiniteConfidence() throws IOException {
        try (RemoteAiAnalyzer client = client()) {
            for (Map<String, Object> model : List.of(
                    Map.<String,Object>of("modelId", "m", "revision", "r", "checkpointSha256", "invalid", "threshold", .5, "tokenizerVersion", "v"),
                    Map.<String,Object>of("modelId", "m", "revision", "r", "checkpointSha256", "b".repeat(64), "threshold", 1.5, "tokenizerVersion", "v"))) {
                Map<String, Object> body = body();
                body.put("model", model);
                response = JSON.writeValueAsString(body);
                assertInvalid(client.analyze(request));
            }
            response = JSON.writeValueAsString(validResponse()).replace("0.95", "NaN");
            assertInvalid(client.analyze(request));
        }
    }

    @Test void incompleteCoverageRemainsExplicitInsteadOfBecomingComplete() throws IOException {
        Map<String, Object> body = body();
        body.put("coverage", Map.of("complete", false, "processedCharacters", 5,
                "totalCharacters", request.text().codePointCount(0, request.text().length()), "windows", 1));
        response = JSON.writeValueAsString(body);
        try (RemoteAiAnalyzer client = client()) {
            AiAnalysisResult result = client.analyze(request);
            assertEquals("COMPLETED", result.status());
            assertFalse(result.coverage().complete());
        }
    }

    @Test void malformedJsonWrongMimeAndHttpFailureNeverReflectSensitiveBody() throws IOException {
        try (RemoteAiAnalyzer client = client()) {
            response = "not-json " + request.text();
            assertInvalid(client.analyze(request));
            response = JSON.writeValueAsString(validResponse()) + " {}";
            assertInvalid(client.analyze(request));
            response = JSON.writeValueAsString(validResponse()).replace("\"schemaVersion\":\"1\"", "\"schemaVersion\":\"1\",\"schemaVersion\":\"1\"");
            assertInvalid(client.analyze(request));
            response = JSON.writeValueAsString(validResponse());
            contentType = "text/html";
            assertInvalid(client.analyze(request));
            responseStatus = 503;
            response = request.text();
            AiAnalysisResult failed = client.analyze(request);
            assertEquals("AI_HTTP_ERROR", failed.error().code());
            assertFalse(failed.toString().contains(request.text()));
        }
    }

    @Test void serviceFailureKeepsSafeCodeButRedactsRemoteMessage() throws IOException {
        Map<String, Object> body = body();
        body.put("status", "FAILED");
        body.put("findings", List.of());
        body.put("model", null);
        body.put("error", Map.of("code", "MODEL_UNAVAILABLE", "message", request.text()));
        response = JSON.writeValueAsString(body);
        try (RemoteAiAnalyzer client = client()) {
            AiAnalysisResult failed = client.analyze(request);
            assertEquals("MODEL_UNAVAILABLE", failed.error().code());
            assertFalse(failed.toString().contains(request.text()));
            assertTrue(failed.findings().isEmpty());
        }
    }

    @Test void invalidRequestFailsBeforeAnyNetworkCall() {
        try (RemoteAiAnalyzer client = client()) {
            assertThrows(IllegalArgumentException.class, () -> client.analyze(new AiAnalysisRequest("1", "r", "c", "wrong", "text", "FULL")));
            assertThrows(IllegalArgumentException.class, () -> client.analyze(new AiAnalysisRequest("1", "r", "c", TextCoordinates.sha256("text"), "text", "OTHER")));
            assertEquals(0, calls.get());
        }
    }

    @Test void timeoutIsExplicitAndIsNotRetried() {
        delayMillis = 500;
        try (RemoteAiAnalyzer client = new RemoteAiAnalyzer(baseUri, Duration.ofSeconds(1), Duration.ofMillis(100))) {
            AiAnalysisResult failed = client.analyze(request);
            assertEquals("FAILED", failed.status());
            assertEquals("AI_TIMEOUT", failed.error().code());
            assertFalse(failed.coverage().complete());
            assertTrue(calls.get() <= 1);
        }
    }

    @Test void unavailableServiceNeverProducesSuccessfulEmptyFindings() {
        server.stop(0);
        try (RemoteAiAnalyzer client = client()) {
            AiAnalysisResult failed = client.analyze(request);
            assertEquals("FAILED", failed.status());
            assertEquals("AI_UNAVAILABLE", failed.error().code());
            assertFalse(failed.coverage().complete());
        }
    }

    @Test void rejectsCredentialBearingUrisAndInvalidDeadlines() {
        assertThrows(IllegalArgumentException.class, () -> new RemoteAiAnalyzer(URI.create("http://user:secret@localhost")));
        assertThrows(IllegalArgumentException.class, () -> new RemoteAiAnalyzer(URI.create("file:///tmp/service")));
        assertThrows(IllegalArgumentException.class, () -> new RemoteAiAnalyzer(baseUri, Duration.ZERO, Duration.ofSeconds(1)));
        assertThrows(IllegalArgumentException.class, () -> new RemoteAiAnalyzer(baseUri, Duration.ofSeconds(1), Duration.ofSeconds(-1)));
    }

    @SuppressWarnings("unchecked") private Map<String, Object> body() {
        return JSON.convertValue(validResponse(), Map.class);
    }
    private static Map<String, Object> finding(String type, int start, int end, double confidence) {
        Map<String, Object> result = new HashMap<>();
        result.put("type", type); result.put("start", start); result.put("end", end); result.put("confidence", confidence);
        return result;
    }
    private static void assertInvalid(AiAnalysisResult result) {
        assertEquals("FAILED", result.status());
        assertEquals("AI_INVALID_RESPONSE", result.error().code());
        assertFalse(result.coverage().complete());
        assertTrue(result.findings().isEmpty());
    }
}
