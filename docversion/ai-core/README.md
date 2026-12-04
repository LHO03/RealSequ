# ai-core

Java 21 AI text-analysis API and HTTP adapter. Its only runtime dependency is Jackson;
it has no Spring, database, rule-engine, document, approval or version-management dependency.
The independent model service owns model loading and inference; this module performs no training.

`AiAnalyzer.analyze(AiAnalysisRequest)` returns `AiAnalysisResult`. `RemoteAiAnalyzer(URI)`
uses a 3-second connect timeout and 90-second request timeout. The overload accepting two
`Duration` values is useful for deployment settings and tests. `health()` issues `GET /health`;
analysis issues `POST /v1/analyze`. Redirects and implicit retries are disabled.

The schema version is the string `"1"`; scopes are `FULL` and `DELTA`. Responses use the
literal `UNICODE_CODE_POINT` and half-open `[start,end)` spans in the original, unnormalized
text. SHA-256 is over its exact UTF-8 bytes. Supported types are `SSN`, `CREDIT_CARD`,
`BANK_ACCOUNT`, `PHONE`, and `EMAIL`. Confidence and model threshold are finite values in
`[0,1]`; neither is a rule score or checksum-verification result.

An operational/protocol error returns `status=FAILED`, no findings, incomplete coverage and
a safe error code/message. Invalid caller input throws `IllegalArgumentException` (null request
throws `NullPointerException`) before sending text. Remote errors and malformed bodies are not
logged or reflected. A service response with `COMPLETED` and `coverage.complete=false` remains
explicitly incomplete; the caller must not treat it as a full-document safe verdict. Failure
responses may have null model/coverage, but must include a structured error and no findings.
Health transport/protocol failures throw a safe `IllegalStateException`.

`TextCoordinates` converts Unicode code-point and Java UTF-16 offsets, rejects surrogate-pair
splits and malformed Unicode, and supplies SHA-256 and full masking (`***`) helpers. The module
never returns a matched sensitive value in an analysis result.

Run standalone contract tests (JDK HTTP fake server; no Docker/model/GPU needed):

```text
mvn -f docversion/ai-core/pom.xml test
```
