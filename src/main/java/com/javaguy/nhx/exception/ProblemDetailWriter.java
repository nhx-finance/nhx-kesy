package com.javaguy.nhx.exception;

import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

@Component
public class ProblemDetailWriter {

    public static final String TRACE_HEADER = "X-Trace-Id";

    private final ObjectMapper objectMapper;
    private final Clock clock;

    public ProblemDetailWriter(ObjectMapper objectMapper, Clock clock) {
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    public ProblemDetail build(HttpStatus status, String code, String detail, String instancePath) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setTitle(status.getReasonPhrase());
        problem.setType(URI.create("urn:nhx:problem:" + code.toLowerCase(java.util.Locale.ROOT).replace('_', '-')));
        if (instancePath != null) {
            problem.setInstance(URI.create(instancePath));
        }
        problem.setProperty("code", code);
        problem.setProperty("traceId", currentTraceId());
        problem.setProperty("timestamp", Instant.now(clock).toString());
        return problem;
    }

    public void write(HttpServletResponse response, HttpStatus status, String code, String detail, String instancePath)
            throws IOException {
        if (response.isCommitted()) {
            return;
        }
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.setHeader(TRACE_HEADER, currentTraceId());
        objectMapper.writeValue(response.getOutputStream(), build(status, code, detail, instancePath));
    }

    public String currentTraceId() {
        String traceId = MDC.get("traceId");
        return traceId != null ? traceId : UUID.randomUUID().toString().replace("-", "");
    }
}
