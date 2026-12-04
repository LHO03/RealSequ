package com.docversion.ai.http;

import com.docversion.ai.api.*;
import com.docversion.ai.text.TextCoordinates;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.HashSet;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Blocking, thread-safe HTTP adapter. It never logs request/response text or reflects a remote
 * exception/error body. Callers must inspect both status and coverage before making a decision.
 * No retries occur here: the owning job layer controls retries and request identifiers.
 */
public final class RemoteAiAnalyzer implements AiAnalyzer, AutoCloseable {
    private static final int MAX_RESPONSE_BYTES = 16 * 1024 * 1024;
    // Accept both the registered KF-DeBERTa response and the contextual six-type model.
    // The coordinator checks the type set against the reported model before deciding.
    private static final Set<String> TYPES = Set.of("SSN", "CREDIT_CARD", "BANK_ACCOUNT",
            "NAME", "PHONE", "EMAIL", "ADDRESS", "URL", "RRN");
    private final HttpClient client;
    private final URI analyzeUri;
    private final URI healthUri;
    private final Duration requestTimeout;
    private final JsonMapper json = JsonMapper.builder()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .build();

    public RemoteAiAnalyzer(URI baseUri) {
        this(baseUri, Duration.ofSeconds(3), Duration.ofSeconds(90));
    }

    public RemoteAiAnalyzer(URI baseUri, Duration connectTimeout, Duration requestTimeout) {
        Objects.requireNonNull(baseUri, "baseUri");
        if (!("http".equalsIgnoreCase(baseUri.getScheme()) || "https".equalsIgnoreCase(baseUri.getScheme()))
                || baseUri.getHost() == null || baseUri.getUserInfo() != null
                || baseUri.getRawQuery() != null || baseUri.getRawFragment() != null)
            throw new IllegalArgumentException("Expected an HTTP(S) base URI without credentials, query or fragment");
        requirePositive(connectTimeout);
        requirePositive(requestTimeout);
        this.requestTimeout = requestTimeout;
        String base = baseUri.toString().replaceAll("/+$", "");
        this.analyzeUri = URI.create(base + "/v1/analyze");
        this.healthUri = URI.create(base + "/health");
        this.client = HttpClient.newBuilder().connectTimeout(connectTimeout)
                .followRedirects(HttpClient.Redirect.NEVER).build();
    }

    @Override public AiAnalysisResult analyze(AiAnalysisRequest request) {
        validateRequest(request);
        try {
            HttpRequest http = HttpRequest.newBuilder(analyzeUri).timeout(requestTimeout)
                    .header("Content-Type", "application/json; charset=utf-8")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(request))).build();
            HttpResponse<byte[]> response = client.send(http, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200)
                return failure(request, "AI_HTTP_ERROR", "AI service returned an unsuccessful HTTP status");
            if (!isJson(response) || response.body().length > MAX_RESPONSE_BYTES)
                return failure(request, "AI_INVALID_RESPONSE", "AI service returned an invalid response");
            AiAnalysisResult result;
            try {
                result = json.readValue(response.body(), AiAnalysisResult.class);
                validateResponse(request, result);
            } catch (IOException | IllegalArgumentException e) {
                // Jackson messages may include portions of the response. Deliberately omit them.
                return failure(request, "AI_INVALID_RESPONSE", "AI service response violated the analysis contract");
            }
            if (!"COMPLETED".equals(result.status())) {
                // A remote error.message could contain the request text. Preserve only a safe code.
                String code = result.error().code();
                return new AiAnalysisResult(result.schemaVersion(), result.requestId(), result.textSha256(),
                        result.status(), result.coordinateSystem(), result.coverage(), result.model(), List.of(),
                        new AiError(code, "AI service did not complete analysis"));
            }
            return result;
        } catch (HttpTimeoutException e) {
            return failure(request, "AI_TIMEOUT", "AI service request timed out");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return failure(request, "AI_INTERRUPTED", "AI service request was interrupted");
        } catch (IOException e) {
            return failure(request, "AI_UNAVAILABLE", "AI service could not be reached");
        }
    }

    /** Health metadata; transport/protocol failure is a safe exception, never a synthetic healthy map. */
    public Map<String, Object> health() {
        try {
            HttpResponse<byte[]> response = client.send(HttpRequest.newBuilder(healthUri)
                    .timeout(requestTimeout).header("Accept", "application/json").GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200 || !isJson(response) || response.body().length > MAX_RESPONSE_BYTES)
                throw new IllegalStateException("AI health request failed");
            Map<String, Object> result = json.readValue(response.body(), new TypeReference<>() { });
            if (result == null || result.isEmpty()) throw new IllegalStateException("AI health response was empty");
            return Collections.unmodifiableMap(new LinkedHashMap<>(result));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("AI health request interrupted");
        } catch (IOException | IllegalArgumentException | NullPointerException e) {
            throw new IllegalStateException("AI health request failed");
        }
    }

    private static void validateRequest(AiAnalysisRequest request) {
        Objects.requireNonNull(request, "request");
        require(AiAnalysisRequest.SCHEMA_VERSION.equals(request.schemaVersion()));
        require(nonblank(request.requestId()) && nonblank(request.contentId()));
        require("FULL".equals(request.scope()) || "DELTA".equals(request.scope()));
        require(request.text() != null && TextCoordinates.sha256(request.text()).equals(request.textSha256()));
    }

    private static void validateResponse(AiAnalysisRequest request, AiAnalysisResult result) {
        require(result != null && AiAnalysisRequest.SCHEMA_VERSION.equals(result.schemaVersion()));
        require(request.requestId().equals(result.requestId()) && request.textSha256().equals(result.textSha256()));
        require(AiAnalysisResult.COORDINATE_SYSTEM.equals(result.coordinateSystem()));
        require(result.status() != null && Set.of("COMPLETED", "FAILED", "UNDETERMINED").contains(result.status()));
        require(result.findings() != null);
        int total = request.text().codePointCount(0, request.text().length());
        AiCoverage coverage = result.coverage();
        if (coverage != null) {
            require(coverage.totalCharacters() == total && coverage.processedCharacters() >= 0
                    && coverage.processedCharacters() <= total && coverage.windows() >= 0);
            require(!coverage.complete() || coverage.processedCharacters() == total);
            require(total == 0 || !coverage.complete() || coverage.windows() > 0);
        }
        if (result.model() != null) validateModel(result.model());
        if ("COMPLETED".equals(result.status())) {
            require(coverage != null && result.model() != null && result.error() == null);
        } else {
            require(result.findings().isEmpty() && result.error() != null);
            require(result.error().code() != null && result.error().code().matches("[A-Z][A-Z0-9_]{0,63}"));
        }
        Set<String> spans = new HashSet<>();
        for (AiFinding finding : result.findings()) {
            require(finding != null && finding.type() != null && TYPES.contains(finding.type()));
            require(finding.start() >= 0 && finding.end() > finding.start() && finding.end() <= total);
            require(probability(finding.confidence()));
            require(spans.add(finding.type() + ":" + finding.start() + ":" + finding.end()));
        }
    }

    private static void validateModel(AiModelInfo model) {
        require(nonblank(model.modelId()) && nonblank(model.revision()) && nonblank(model.tokenizerVersion()));
        require(model.checkpointSha256() != null && model.checkpointSha256().matches("[0-9a-f]{64}"));
        require(probability(model.threshold()));
    }

    private static boolean probability(double value) {
        return Double.isFinite(value) && value >= 0 && value <= 1;
    }

    private static AiAnalysisResult failure(AiAnalysisRequest request, String code, String message) {
        int count = request.text().codePointCount(0, request.text().length());
        return new AiAnalysisResult(AiAnalysisRequest.SCHEMA_VERSION, request.requestId(), request.textSha256(),
                "FAILED", AiAnalysisResult.COORDINATE_SYSTEM, new AiCoverage(false, 0, count, 0),
                null, List.of(), new AiError(code, message));
    }

    private static boolean isJson(HttpResponse<?> response) {
        return response.headers().firstValue("Content-Type")
                .map(value -> value.split(";", 2)[0].trim().equalsIgnoreCase("application/json")).orElse(false);
    }

    private static void requirePositive(Duration duration) {
        if (duration == null || duration.isNegative() || duration.isZero())
            throw new IllegalArgumentException("Timeout must be positive");
    }
    private static boolean nonblank(String text) { return text != null && !text.isBlank(); }
    private static void require(boolean valid) {
        if (!valid) throw new IllegalArgumentException("Invalid AI analysis contract");
    }

    @Override public void close() { client.close(); }
}
