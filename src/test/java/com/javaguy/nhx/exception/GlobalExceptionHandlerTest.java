package com.javaguy.nhx.exception;

import com.javaguy.nhx.exception.custom.BadRequestException;
import com.javaguy.nhx.exception.custom.ConflictException;
import com.javaguy.nhx.exception.custom.ForbiddenException;
import com.javaguy.nhx.exception.custom.InternalServerException;
import com.javaguy.nhx.exception.custom.KycNotVerifiedException;
import com.javaguy.nhx.exception.custom.ResourceNotFoundException;
import com.javaguy.nhx.exception.custom.ServiceUnavailableException;
import com.javaguy.nhx.exception.custom.UnauthorizedException;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.time.Clock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GlobalExceptionHandlerTest {

    private GlobalExceptionHandler handler;
    private HttpServletRequest request;

    @BeforeEach
    void setUp() {
        handler = new GlobalExceptionHandler(new ProblemDetailWriter(null, Clock.systemUTC()));
        request = mock(HttpServletRequest.class);
        when(request.getRequestURI()).thenReturn("/api/test");
    }

    @Test
    void mapsStatusesConsistently() {
        assertProblem(handler.handleBaseException(new ResourceNotFoundException("missing"), request), 404);
        assertProblem(handler.handleBaseException(new BadRequestException("bad"), request), 400);
        assertProblem(handler.handleBaseException(new UnauthorizedException("no"), request), 401);
        assertProblem(handler.handleBaseException(new ForbiddenException("no"), request), 403);
        assertProblem(handler.handleBaseException(new ConflictException("dup"), request), 409);
        assertProblem(handler.handleBaseException(new ServiceUnavailableException("down"), request), 503);
    }

    @Test
    void kycNotVerifiedUsesForbiddenStatusAndStableCode() {
        ResponseEntity<ProblemDetail> response = handler.handleBaseException(
                new KycNotVerifiedException("Verify KYC"), request);
        assertProblem(response, 403);
        assertThat(response.getBody().getProperties().get("code")).isEqualTo("KYC_NOT_VERIFIED");
    }

    @Test
    void internalServerErrorNeverLeaksExceptionMessage() {
        ResponseEntity<ProblemDetail> response = handler.handleBaseException(
                new InternalServerException("jdbc secret detail"), request);
        assertProblem(response, 500);
        assertThat(response.getBody().getDetail()).doesNotContain("jdbc secret detail");
    }

    @Test
    void unknownRouteMapsTo404() {
        assertProblem(handler.handleNoResource(
                new NoResourceFoundException(HttpMethod.GET, "/missing", "not found"), request), 404);
    }

    @Test
    void oversizeUploadMapsTo413() {
        assertProblem(handler.handleMaxUploadSize(new MaxUploadSizeExceededException(1024), request), 413);
    }

    @Test
    void malformedJsonDoesNotEchoParserCause() {
        ResponseEntity<ProblemDetail> response = handler.handleUnreadable(
                new HttpMessageNotReadableException("internal parser detail", mock(org.springframework.http.HttpInputMessage.class)), request);
        assertProblem(response, 400);
        assertThat(response.getBody().getDetail()).doesNotContain("internal parser detail");
    }

    private void assertProblem(ResponseEntity<ProblemDetail> response, int status) {
        assertThat(response.getStatusCode().value()).isEqualTo(status);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().getStatus()).isEqualTo(status);
        assertThat(response.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
        assertThat(response.getBody().getProperties()).containsKeys("code", "traceId", "timestamp");
    }
}
