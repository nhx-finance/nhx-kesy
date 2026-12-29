# Centralized Exception Handling Flow

The API uses a uniform RFC 7807 `application/problem+json` error contract, produced by two distinct mechanisms depending on **where** an exception or rejection occurs:

1. **Inside DispatcherServlet** (controllers, method arguments/bodies, Bean Validation, multipart handling, JPA/SQL exceptions, and method-security `@PreAuthorize` interceptors): handled by `GlobalExceptionHandler` (`@RestControllerAdvice`), which builds a `ProblemDetail` via `ProblemDetailWriter` and returns a `ResponseEntity<ProblemDetail>` with `Content-Type: application/problem+json`.
2. **Outside DispatcherServlet in the Spring Security filter chain** (CSRF filter, username/password or URL security checks before servlet dispatch, `ExceptionTranslationFilter`): handled by `SecurityConfig`'s `AuthenticationEntryPoint` and `AccessDeniedHandler`, which write directly to the `HttpServletResponse` via `ProblemDetailWriter.write(...)`.

Filter exceptions do **not** flow through `@ControllerAdvice` — `@ControllerAdvice` only applies to handler/dispatch exceptions once DispatcherServlet is invoked. And `JwtAuthenticationFilter` does not throw authentication exceptions into either handler: it catches token problems itself, clears `SecurityContextHolder`, and continues the chain unauthenticated.

## End-to-end flow diagram

```mermaid
flowchart TD
    Req["HTTP request"] --> TF["TraceIdFilter (OncePerRequestFilter, order HIGHEST_PRECEDENCE + 10)"]
    TF --> T1["Accept incoming X-Trace-Id only if matches ^[A-Za-z0-9-]{16,64}$ else generate 32-hex UUID; put MDC traceId; set response X-Trace-Id header"]
    T1 --> Chain["Servlet filter chain -> Spring Security filter chain (before DispatcherServlet)"]

    Chain --> CSRF["CsrfFilter checks CSRF on non-safe non-exempt requests"]
    CSRF -- "CsrfException thrown in filter chain" --> EDH["ExceptionTranslationFilter delegates to accessDeniedHandler in SecurityConfig"]
    EDH --> PW1["ProblemDetailWriter.write(response, 403, CSRF_TOKEN_INVALID, 'CSRF token is missing or invalid', requestURI)"]

    CSRF -- "Pass / ignored / safe method" --> JF["JwtAuthenticationFilter (OncePerRequestFilter, before UsernamePasswordAuthenticationFilter)"]
    JF --> JWT{"Token present (Bearer preferred, else accessToken cookie)?"}
    JWT -- "No" --> Unauth["SecurityContext remains empty -> continue chain"]
    JWT -- "Yes" --> Parse["try authenticate(jwt, request)"]
    Parse --> BadJWT{"Invalid signature/type/expiry, user disabled/missing, ver mismatch, jti denylisted, or other Exception?"}
    BadJWT -- "Yes (caught inside filter)" --> Clear["reject(reason): SecurityContextHolder.clearContext(); log.debug reason only"]
    BadJWT -- "No" --> SetAuth["Set UsernamePasswordAuthenticationToken(UserPrincipal, authorities)"]
    Clear --> Unauth
    SetAuth --> Unauth2["Continue chain with authenticated SecurityContext"]
    Unauth --> AuthZ["AuthorizationFilter / security URL rules"]
    Unauth2 --> AuthZ

    AuthZ -- "Unauthenticated on protected URL -> AuthenticationException" --> ETL["ExceptionTranslationFilter starts entry point"]
    AuthZ -- "AccessDeniedException in URL filter chain (URL role rule e.g. non-ADMIN on /api/admin/users/**, /api/admin/mints/*/reconcile, non-admin/non-reviewer on /api/admin/kyc/**, or non-ADMIN on /actuator/**)" --> EDH2["ExceptionTranslationFilter delegates to accessDeniedHandler (or entry point if anonymous)"]
    ETL --> AE["SecurityConfig authenticationEntryPoint -> ProblemDetailWriter.write(401, UNAUTHORIZED, 'Authentication is required to access this resource', uri)"]
    EDH2 -- "CsrfException" --> PW1
    EDH2 -- "Other AccessDeniedException" --> PW2["ProblemDetailWriter.write(403, FORBIDDEN, 'Access is denied', uri)"]
    EDH2 -- "Anonymous + AccessDeniedException" --> ETL

    AuthZ -- "Passes (or permitAll)" --> DS["DispatcherServlet (inside servlet boundary -> @ControllerAdvice applies)"]

    DS --> Route["Find controller handler or throw NoResourceFoundException / HttpRequestMethodNotSupportedException / HttpMediaTypeNotSupportedException"]
    Route --> MS["@PreAuthorize method security interceptor (MethodSecurityInterceptor)"]
    MS -- "AccessDeniedException" --> GEH_AD["GlobalExceptionHandler.handleAccessDenied -> 403 FORBIDDEN (detail 'You do not have permission to access this resource')"]
    MS -- "AuthenticationException" --> GEH_AE["GlobalExceptionHandler.handleAuthentication -> 401 UNAUTHORIZED"]
    MS -- "Authorized" --> Ctrl["Controller method + @Valid body/param binding + @RequestPart multipart handling"]

    Ctrl -- "Throws exception (BaseException, validation, DataIntegrityViolationException, OptimisticLockException, MultipartException, etc.)" --> GEH["GlobalExceptionHandler @ExceptionHandler methods"]
    Ctrl --> Out["Normal 2xx ResponseEntity JSON or binary stream"]
    Route -- "Route / HTTP method / media type exception" --> GEH
    Ctrl -- "Unhandled Exception" --> GEH_ALL["GlobalExceptionHandler.handleAllUncaughtException -> 500 INTERNAL_ERROR (static detail, server log stack trace)"]

    GEH --> GE_Build["problemWriter.build(status, code, safeDetail, request.getRequestURI()) + problem.setTitle(...) + optional errors property"]
    GE_Build --> GE_Resp["ResponseEntity.status(status).contentType(application/problem+json).header('X-Trace-Id', problemWriter.currentTraceId()).body(problemDetail)"]

    PW1 --> Done["Committed JSON response with application/problem+json"]
    AE --> Done
    PW2 --> Done
    GE_Resp --> Done
    Out --> Done
    Done --> Fin["TraceIdFilter finally removes MDC traceId"]
```

### Key separation points in that diagram

- `JwtAuthenticationFilter.authenticate` wraps everything in `try/catch`: catches `JwtException | IllegalArgumentException`, then `UsernameNotFoundException`, then generic `Exception` (e.g. DB failure during user lookup). It never calls `response.sendError` or `ProblemDetailWriter` directly. Clearing `SecurityContextHolder` means:
  - On protected endpoints, downstream authorization denies an anonymous request and `authenticationEntryPoint` writes the `401` problem JSON.
  - On `permitAll` endpoints, the request proceeds normally without an authenticated principal.
- `@PreAuthorize` denials happen via Spring AOP method-security interceptors around controller/service method invocation inside DispatcherServlet, so `AccessDeniedException` is caught by `GlobalExceptionHandler.handleAccessDenied` and produces `code = FORBIDDEN` with detail `"You do not have permission to access this resource"` — distinct from URL-level denials in the filter chain whose detail is `"Access is denied"`.
- Specific `/api/admin/...` URL subtree matchers now sit **before** the broad `/api/admin/**` rule in `SecurityConfig` (ordered, first match wins): `/api/admin/users/**` -> `ADMIN`; `/api/admin/kyc/**` -> `ADMIN` or `KYC_REVIEWER`; `/api/admin/mints/*/reconcile` and `/api/admin/mints/*/payments/confirm` -> `ADMIN`; `/api/admin/mints/*/approve` and `/reject` -> `ADMIN` or `MINT_APPROVER`; `/api/admin/mints/*/execute` -> `ADMIN` or `MINT_EXECUTOR`. Callers failing these URL rules are rejected in the filter chain with `AccessDeniedHandler` (`403` `FORBIDDEN`, `detail: "Access is denied"`) via `ProblemDetailWriter` and never reach `@ControllerAdvice`. By contrast, broad `/api/admin/**` allows all four staff roles (`ADMIN`, `MINT_APPROVER`, `MINT_EXECUTOR`, `KYC_REVIEWER`) for remaining admin paths such as `GET /api/admin/mints` and audit/attempt list endpoints: there a `KYC_REVIEWER` **passes** URL authorization and is denied by method `@PreAuthorize` inside DispatcherServlet, producing `GlobalExceptionHandler`'s `403` body (`detail: "You do not have permission to access this resource"`). `/execute` four-eyes rejections (approver == executor) are thrown by service `ForbiddenException` inside MVC (`403` `FORBIDDEN`, service detail message).

## `ProblemDetailWriter` output structure

`src/main/java/com/javaguy/nhx/exception/ProblemDetailWriter.java` is a `@Component` used by both `GlobalExceptionHandler` (injected via `ObjectProvider<ProblemDetailWriter>`) and `SecurityConfig`.

`build(HttpStatus status, String code, String detail, String instancePath)`:

- `status`: HTTP status value
- `detail`: provided safe detail string
- `title`: `status.getReasonPhrase()` by default; `GlobalExceptionHandler.respond` overrides it via `problem.setTitle(title)` (e.g. `"Validation failed"`, `"Malformed request"`, `"Invalid parameter"`, `"Concurrent update"`)
- `type`: `URI.create("urn:nhx:problem:" + code.toLowerCase(Locale.ROOT).replace('_', '-'))` — for example `urn:nhx:problem:kyc-not-verified`
- `instance`: `URI.create(request.getRequestURI())` when non-null — path only, never query parameters (so `?side=...` or SAS query strings never land in `instance`)
- Properties (`problem.setProperty`):
  - `"code"` = `code`
  - `"traceId"` = `MDC.get("traceId")` (or random 32-hex fallback if MDC absent, e.g. non-request thread)
  - `"timestamp"` = `Instant.now(clock).toString()` (UTC `Clock` bean)
- `errors` property added by `GlobalExceptionHandler.respond` when non-null — a `List<Map<String, String>>` of `field`, `code`, `message` only. **`rejectedValue` is never included.**

`write(HttpServletResponse response, ...)`:

- Returns immediately without touching the response if `response.isCommitted()`.
- Sets `response.setStatus(status.value())`, `response.setContentType("application/problem+json")`, header `X-Trace-Id` = `currentTraceId()`, and serializes `build(...)` to `response.getOutputStream()` using Jackson `ObjectMapper`.

Example filter-chain `401` body:

```json
{
  "type": "urn:nhx:problem:unauthorized",
  "title": "Unauthorized",
  "status": 401,
  "detail": "Authentication is required to access this resource",
  "instance": "/api/user",
  "code": "UNAUTHORIZED",
  "traceId": "7c9e0b1a2d3f40518293a4b5c6d7e8f0",
  "timestamp": "2026-12-29T11:20:04.456Z"
}
```

Example CSRF failure (`403`) body from `SecurityConfig.accessDeniedHandler`:

```json
{
  "type": "urn:nhx:problem:csrf-token-invalid",
  "title": "Forbidden",
  "status": 403,
  "detail": "CSRF token is missing or invalid",
  "instance": "/api/auth/refresh",
  "code": "CSRF_TOKEN_INVALID",
  "traceId": "7c9e0b1a2d3f40518293a4b5c6d7e8f0",
  "timestamp": "2026-12-29T11:20:04.460Z"
}
```

Example `BaseException` example for `KycNotVerifiedException` (`403`, `code = KYC_NOT_VERIFIED`, `type = urn:nhx:problem:kyc-not-verified`): `title` = `"Forbidden"` (status reason phrase), `detail` = exception message (`"User KYC must be verified to link a wallet"`).

## `GlobalExceptionHandler` mapping reference

Exact handlers in `src/main/java/com/javaguy/nhx/exception/GlobalExceptionHandler.java`:

| Handler method | Exception classes | HTTP status | `code` | `detail` rule and extras |
|---|---|---|---|---|
| `handleBaseException` | `BaseException` (and subclasses) | `ex.getStatus()` | `ex.getCode()` | For 5xx: `defaultDetail(status)` = `"An unexpected error occurred. Please try again later."` (exception message hidden). For non-5xx: `ex.getMessage()` if non-blank else reason phrase. Logs `warn` for non-5xx (`code`, `status`, `path`) and `error` with stack trace for 5xx. No `errors`. |
| `handleBindingException` | `MethodArgumentNotValidException`, `BindException` | `400` | `VALIDATION_FAILED` | `detail = "One or more fields have validation errors"`; title `"Validation failed"`; `errors[]` = `{field: error.getField(), code: error.getCode() ?: "INVALID", message: error.getDefaultMessage() ?: "Invalid value"}`. No `rejectedValue`. |
| `handleConstraintViolation` | `ConstraintViolationException` | `400` | `VALIDATION_FAILED` | `detail = "One or more parameters failed validation"`; `errors[]` `{field: v.getPropertyPath().toString(), code: constraint annotation simple name (or "INVALID"), message: v.getMessage()}`. |
| `handleMethodValidation` | `HandlerMethodValidationException` | `400` | `VALIDATION_FAILED` | `detail = "One or more request parameters failed validation"`, `errors` omitted. |
| `handleMissingPart` | `MissingServletRequestPartException` | `400` | `MISSING_REQUEST_PART` | `detail = "Missing required request part: " + ex.getRequestPartName()` (part name like `data` or `documentFront`, not file contents). |
| `handleMissingParameter` | `MissingServletRequestParameterException` | `400` | `MISSING_PARAMETER` | `detail = "Required parameter '" + ex.getParameterName() + "' is missing"`. |
| `handleUnreadable` | `HttpMessageNotReadableException` | `400` | `MALFORMED_REQUEST` | `detail = "Request body is missing or malformed"` (parser cause never exposed). |
| `handleTypeMismatch` | `MethodArgumentTypeMismatchException` | `400` | `MALFORMED_REQUEST` | Title `"Invalid parameter"`; `detail = "Parameter '" + ex.getName() + "' must be a " + requiredTypeSimpleName` (parameter name and type class simple name, not rejected input value). |
| `handleMaxUploadSize` | `MaxUploadSizeExceededException` | `413` (`HttpStatus.CONTENT_TOO_LARGE`) | `PAYLOAD_TOO_LARGE` | `detail = "Uploaded file or request exceeds the maximum allowed size"`. |
| `handleMultipart` | `MultipartException` (when not the more specific max-size subclass — max-size handler matches first) | `400` | `MALFORMED_MULTIPART` | `detail = "The multipart upload could not be processed"`. |
| `handleMethodNotSupported` | `HttpRequestMethodNotSupportedException` | `405` | `METHOD_NOT_ALLOWED` | `detail = "HTTP method " + ex.getMethod() + " is not supported for this endpoint"`. |
| `handleMediaType` | `HttpMediaTypeNotSupportedException` | `415` | `UNSUPPORTED_MEDIA_TYPE` | `detail = "Request content type is not supported"`. |
| `handleNoResource` | `NoResourceFoundException` | `404` | `RESOURCE_NOT_FOUND` | Title is `"Resource not found"` (passed as custom title to `respond`, not the raw reason phrase `"Not Found"`); `detail = "The requested resource was not found"`. |
| `handleDataIntegrity` | `DataIntegrityViolationException` | SQLState `23502` -> `400`; all other mapped states (`23505`, `23503`, or unknown) -> `409` | `23505` -> `DUPLICATE_RESOURCE`; `23503` -> `FOREIGN_KEY_VIOLATION`; `23502` -> `MISSING_REQUIRED_FIELD`; other/null -> `DATA_INTEGRITY_VIOLATION` | Always static `detail = "The request conflicts with existing data constraints"`. SQL state is found by walking `Throwable.getCause()` chain for `java.sql.SQLException`; constraint names and SQL strings never returned. Logs `warn` with `sqlState` and `path` only (not SQL message). |
| `handleOptimisticLock` | `OptimisticLockingFailureException`, `OptimisticLockException` | `409` | `CONCURRENT_MODIFICATION` | Title `"Concurrent update"`; `detail = "The resource was modified by another request; reload and retry"`. Logs `warn` path only. |
| `handleAccessDenied` | `org.springframework.security.access.AccessDeniedException` | `403` | `FORBIDDEN` | Title `"Forbidden"`, `detail = "You do not have permission to access this resource"`. |
| `handleAuthentication` | `org.springframework.security.core.AuthenticationException` | `401` | `UNAUTHORIZED` | Title `"Unauthorized"`, `detail = "Authentication credentials are missing or invalid"`. |
| `handleIllegalArgument` | `IllegalArgumentException` | `400` | `INVALID_ARGUMENT` | `detail = "A request parameter or value is invalid"` (does not expose arbitrary `IllegalArgumentException` messages). |
| `handleAllUncaughtException` | `Exception` (fallback for anything uncaught) | `500` | `INTERNAL_ERROR` | Title `"Internal server error"`, `detail = "An unexpected error occurred. Please try again later."`. Logs `error` with `path`, `ex.getClass().getName()`, and full server-side stack trace (`log.error("Unhandled exception path={} type={}", path, className, ex)`). |

**KYC submission persistence exception mapping (post-hardening):** `KycService.submitDocuments` runs storage uploads and compensation outside a surrounding transaction, then calls `KycSubmissionPersistence.persistSubmission` (its own `@Transactional` bean method). If persistence fails, compensation runs (persisting failed storage `delete` calls to `kyc_storage_cleanup_tasks`) and `KycService` rethrows the original `RuntimeException` unchanged. Therefore:
- `DataIntegrityViolationException` reaches `handleDataIntegrity` (SQLState-based `400`/`409` codes above) instead of being wrapped into a 503.
- `OptimisticLockingFailureException` / JPA `OptimisticLockException` reaches `handleOptimisticLock` (`409` `CONCURRENT_MODIFICATION`).
- `BaseException` (`ConflictException` etc.) reaches `handleBaseException` (its own status/code).
- Unexpected non-`BaseException` `RuntimeException` reaches `handleAllUncaughtException` (`500` `INTERNAL_ERROR`, static detail, server-side stack trace only).
- Storage I/O failures from `DocumentStorageService.store` still surface as `StorageException` (`503` `STORAGE`, static detail), and the defensive non-`RuntimeException` branch in `KycService` would also wrap in `StorageException` (`503`).

## `BaseException` subclass codes

`BaseException.codeFromType(Class<?>)` derives codes by stripping trailing `"Exception"` and converting CamelCase to `UPPER_SNAKE_CASE`, unless a constructor overrides the code explicitly. Exact overrides in code:

- `InvalidMintStatusTransitionException`: `409`, explicit code `"MINT_INVALID_TRANSITION"` (instead of derived name).
- `TooManyRequestsException`: `429`, explicit code `"TOO_MANY_REQUESTS"`.
- `WalletNotVerifiedException`: `403`, explicit code `"WALLET_NOT_VERIFIED"` (same as derived anyway).
- `ValidationException`: `400`, explicit code `"VALIDATION_FAILED"`.

Derived codes used by current subclasses (verified against `src/main/java/com/javaguy/nhx/exception/custom/`):

| Exception class | HTTP status | `code` | Typical `detail` source |
|---|---|---|---|
| `BadRequestException` | 400 | `BAD_REQUEST` | Service message (e.g. `"side must be either front or back"`, `"Decision status must be..."`) |
| `InvalidDocumentException` | 400 | `INVALID_DOCUMENT` | File validator message (never includes file content) |
| `InvalidMintAmountException` | 400 | `INVALID_MINT_AMOUNT` | Amount validation message |
| `UnauthorizedException` | 401 | `UNAUTHORIZED` | Auth message (e.g. `"Invalid or expired OTP"`, `"Invalid payment signature"`) |
| `AccountDisabledException` | 403 | `ACCOUNT_DISABLED` | `"Account is disabled"` |
| `EmailNotVerifiedException` | 403 | `EMAIL_NOT_VERIFIED` | `"Please verify your email before logging in"` |
| `ForbiddenException` | 403 | `FORBIDDEN` | Service reason (e.g. four-eyes approver/executor message) |
| `KycNotVerifiedException` | 403 | `KYC_NOT_VERIFIED` | KYC requirement message |
| `WalletMismatchException` | 403 | `WALLET_MISMATCH` | Wallet ownership/network/key mismatch message |
| `ResourceNotFoundException` | 404 | `RESOURCE_NOT_FOUND` | Entity-specific safe message (e.g. `"Document not found"`, `"Mint request not found"`) |
| `ConflictException` | 409 | `CONFLICT` | Conflict message (duplicate email, stale version, KYC state conflict, etc.) |
| `WalletAlreadyWhitelistedException` | 409 | `WALLET_ALREADY_WHITELISTED` | `"Wallet is already registered"` |
| `InternalServerException` | 500 | `INTERNAL_SERVER` | Static generic 5xx detail (not message) |
| `ServiceUnavailableException` | 503 | `SERVICE_UNAVAILABLE` | Static generic 5xx detail (mirror node/webhook/multisig causes hidden from client) |
| `StorageException` | 503 | `STORAGE` | Static generic 5xx detail (storage/blob causes hidden from client) |

Note `SdkDefinitiveRejectionException` extends `BadRequestException` and `SdkAmbiguousOutcomeException` extends `RuntimeException` (neither `BaseException`), but `AdminMintService` catches SDK HTTP/network failures and throws those, and `MintExecutionService`/`MintReconciliationScheduler` catch them before they reach controllers — so neither is a normal client-facing error response.

## `X-Trace-Id` header and log correlation

- `TraceIdFilter` is a `@Component` `OncePerRequestFilter` with `@Order(Ordered.HIGHEST_PRECEDENCE + 10)`, so it runs early enough to wrap the Spring Security filter chain, including authentication entry point and access-denied handler responses.
- Response header `X-Trace-Id` is set on every normal response by `TraceIdFilter` and explicitly on `GlobalExceptionHandler` `ResponseEntity` and `ProblemDetailWriter.write` responses (all read the same MDC `traceId`).
- `application.yml` sets `logging.pattern.level: "%5p [traceId=%X{traceId:-}]"` — logback lines include `[traceId=...]` when inside a request MDC scope and empty `[]` fallback outside it.
- CORS exposes `X-Trace-Id` to browser clients: `SecurityConfig.corsConfigurationSource()` sets `exposedHeaders` to `List.of("X-Trace-Id")` so JavaScript on allowed origins can read the header cross-origin.
- Audit services (`MintAuditService`, `KycAuditSupport`) copy MDC `traceId` into `mint_audit_events.trace_id` and `kyc_audit_events.trace_id` (truncated to 64 chars), linking audit records to request logs.
- Incoming `X-Trace-Id` validation restricts to `^[A-Za-z0-9-]{16,64}$`, preventing CR/LF log injection or oversized header abuse through trace values.

## Information-leak boundaries and async behavior

- **5xx static detail:** any `BaseException` with a 5xx status (`InternalServerException` 500, `ServiceUnavailableException` 503, `StorageException` 503) and uncaught `Exception` returns the fixed string `"An unexpected error occurred. Please try again later."`. Upstream Mirror Node bodies, SDK error bodies, Azure storage error strings, database constraint names, and exception class names are **never** returned in `detail`.
- **4xx messages:** service-authored `BaseException` 4xx messages are returned directly and are intentionally user-safe (`safeMessage` fallback to HTTP reason phrase only when message is null/blank). Binding errors never serialize the rejected input (`rejectedValue` omitted). Malformed JSON (`HttpMessageNotReadableException`) never exposes Jackson source snippets or line contents.
- **Stack traces and SQL details:** stack traces are logged on the server (`log.error(..., ex)` for 5xx and unexpected exceptions) and never serialized in `ProblemDetail`. Server logs are therefore sensitive operational data (an uncaught Hibernate/PSQL exception stack trace can include SQL or vendor detail in the server log), whereas HTTP clients receive only the safe `ProblemDetail` body.
- **Filter chain non-leakage:** `JwtAuthenticationFilter` logs token rejection at `debug` using `ex.getClass().getSimpleName()` (or fixed short reasons like `"token version mismatch"`), never JWT strings or user passwords. Filter-chain security handlers pass static messages into `ProblemDetailWriter` — never `authException.getMessage()` (which could echo parsing details).
- **Async boundaries and exception translation:**
  - Notification email delivery runs on the scheduled `NotificationOutboxRelay` pool thread, not on the HTTP request thread. Failures in `OutboxEmailSender.send` are caught by the relay loop and recorded in `notification_outbox.last_error` as `e.getClass().getSimpleName()` only — they never propagate back into the original HTTP request or throw a stack trace to a client. Logs from the relay also run outside `TraceIdFilter` MDC (so scheduled thread logs show empty traceId unless a trace is set).
  - `MintReconciliationScheduler.reconcile()` catches exceptions around `reconcileBatch()` and logs safe failure lines, so a scheduler failure never surfaces to an HTTP response or crashes the scheduler thread permanently.
  - KYC document streaming returns `ResponseEntity<Resource>` backed by a custom `StreamResource` wrapping the already-opened `InputStream`. Errors that happen during initial `open()` (`ResourceNotFoundException`, `StorageException`) happen inside the controller invocation and map cleanly through `GlobalExceptionHandler` (`404` or `503` `ProblemDetail`). Once response streaming has begun and bytes/headers are committed to the servlet response, a mid-stream I/O failure cannot be rewritten into a clean JSON `ProblemDetail` body — servlet error handling closes/terminates the connection and never injects stack traces into the stream body.
  - Validation exceptions thrown by `@Validated` method parameters on controllers (such as `@Min`/`@Max` on `page`/`size`) are handled by `ConstraintViolationException` or `HandlerMethodValidationException` handlers returning `400` `VALIDATION_FAILED` with safe messages.
