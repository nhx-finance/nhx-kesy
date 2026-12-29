package com.javaguy.nhx.controller;

import tools.jackson.databind.ObjectMapper;
import com.javaguy.nhx.exception.custom.ConflictException;
import com.javaguy.nhx.exception.custom.InvalidDocumentException;
import com.javaguy.nhx.exception.custom.ResourceNotFoundException;
import com.javaguy.nhx.exception.custom.StorageException;
import com.javaguy.nhx.model.dto.request.KycSubmissionRequest;
import com.javaguy.nhx.model.dto.response.KycStatusResponse;
import com.javaguy.nhx.model.dto.response.KycSubmissionResponse;
import com.javaguy.nhx.model.enums.KycStatus;
import com.javaguy.nhx.security.CustomUserDetailsService;
import com.javaguy.nhx.security.JwtTokenProvider;
import com.javaguy.nhx.security.WithUserPrincipal;
import com.javaguy.nhx.service.kyc.KycFileService;
import com.javaguy.nhx.service.kyc.KycService;
import com.javaguy.nhx.service.storage.StorageObjectContent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import com.javaguy.nhx.repository.RevokedAccessTokenRepository;

@WebMvcTest(KycController.class)
@org.springframework.context.annotation.Import({KycControllerTest.SliceClockConfig.class, com.javaguy.nhx.exception.ProblemDetailWriter.class})
class KycControllerTest {
    @MockitoBean private RevokedAccessTokenRepository revokedAccessTokenRepository;


    @org.springframework.boot.test.context.TestConfiguration
    static class SliceClockConfig {
        @org.springframework.context.annotation.Bean
        java.time.Clock sliceClock() {
            return java.time.Clock.systemUTC();
        }
    }

    @Autowired
    private WebApplicationContext context;

    private MockMvc mockMvc;

    @MockitoBean
    private KycService kycService;
    @MockitoBean
    private KycFileService kycFileService;
    @MockitoBean
    private JwtTokenProvider jwtTokenProvider;
    @MockitoBean
    private CustomUserDetailsService customUserDetailsService;
    @Autowired
    private ObjectMapper objectMapper;

    private KycSubmissionRequest kycSubmissionRequest;
    private MockMultipartFile documentFront;
    private MockMultipartFile documentBack;
    private KycSubmissionResponse kycSubmissionResponse;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();

        kycSubmissionRequest = new KycSubmissionRequest();
        kycSubmissionRequest.setFullName("John Doe");
        kycSubmissionRequest.setDob(LocalDate.of(1990, 1, 1));
        kycSubmissionRequest.setDocumentType("PASSPORT");
        kycSubmissionRequest.setDocumentNumber("12345");
        documentFront = new MockMultipartFile("documentFront", "front.jpg", MediaType.IMAGE_JPEG_VALUE, new byte[]{1, 2, 3});
        documentBack = new MockMultipartFile("documentBack", "back.jpg", MediaType.IMAGE_JPEG_VALUE, new byte[]{4, 5, 6});
        kycSubmissionResponse = KycSubmissionResponse.builder()
                .kycId(UUID.randomUUID().toString())
                .submissionId(UUID.randomUUID().toString())
                .status(KycStatus.SUBMITTED.name())
                .message("Submitted")
                .build();
    }

    @Test
    @WithUserPrincipal(roles = "ROLE_INSTITUTIONAL_USER")
    void initiateKyc_Authenticated_ReturnsAcceptedWithCaseId() throws Exception {
        String caseId = UUID.randomUUID().toString();
        when(kycService.initiateKyc(any(UUID.class)))
                .thenReturn(Map.of("kycId", caseId, "status", KycStatus.INITIATED.name(), "message", "Started"));

        mockMvc.perform(post("/api/kyc/initiate").with(csrf()))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.kycId").value(caseId))
                .andExpect(jsonPath("$.status").value("INITIATED"));
    }

    @Test
    void initiateKyc_Unauthenticated_ReturnsUnauthorized() throws Exception {
        mockMvc.perform(post("/api/kyc/initiate").with(csrf()))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @WithUserPrincipal(roles = "ROLE_INSTITUTIONAL_USER")
    void initiateKyc_UserNotFound_ReturnsProblemJson() throws Exception {
        when(kycService.initiateKyc(any(UUID.class))).thenThrow(new ResourceNotFoundException("User not found"));

        mockMvc.perform(post("/api/kyc/initiate").with(csrf()))
                .andExpect(status().isNotFound())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"))
                .andExpect(jsonPath("$.traceId").exists());
    }

    @Test
    @WithUserPrincipal(roles = "ROLE_INSTITUTIONAL_USER")
    void submitKycDocuments_Authenticated_ReturnsAccepted() throws Exception {
        when(kycService.submitDocuments(any(UUID.class), any(KycSubmissionRequest.class), eq(documentFront), isNull()))
                .thenReturn(kycSubmissionResponse);

        mockMvc.perform(multipart("/api/kyc/submit")
                        .file(documentFront)
                        .file(new MockMultipartFile("data", "data", MediaType.APPLICATION_JSON_VALUE,
                                objectMapper.writeValueAsBytes(kycSubmissionRequest)))
                        .with(csrf()))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value(KycStatus.SUBMITTED.name()))
                .andExpect(jsonPath("$.submissionId").value(kycSubmissionResponse.getSubmissionId()));
    }

    @Test
    void submitKycDocuments_Unauthenticated_ReturnsUnauthorized() throws Exception {
        mockMvc.perform(multipart("/api/kyc/submit")
                        .file(documentFront)
                        .file(new MockMultipartFile("data", "data", MediaType.APPLICATION_JSON_VALUE,
                                objectMapper.writeValueAsBytes(kycSubmissionRequest)))
                        .with(csrf()))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @WithUserPrincipal(roles = "ROLE_INSTITUTIONAL_USER")
    void submitKycDocuments_MissingDocumentFront_Returns400ProblemJson() throws Exception {
        mockMvc.perform(multipart("/api/kyc/submit")
                        .file(new MockMultipartFile("data", "data", MediaType.APPLICATION_JSON_VALUE,
                                objectMapper.writeValueAsBytes(kycSubmissionRequest)))
                        .with(csrf()))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON));
    }

    @Test
    @WithUserPrincipal(roles = "ROLE_INSTITUTIONAL_USER")
    void submitKycDocuments_MissingDataPart_Returns400ProblemJson() throws Exception {
        mockMvc.perform(multipart("/api/kyc/submit")
                        .file(documentFront)
                        .with(csrf()))
                .andExpect(status().isBadRequest());
    }

    @Test
    @WithUserPrincipal(roles = "ROLE_INSTITUTIONAL_USER")
    void submitKycDocuments_InvalidBeanFields_Returns400WithErrorsAndNoRejectedValue() throws Exception {
        KycSubmissionRequest invalid = new KycSubmissionRequest();
        invalid.setFullName("");
        invalid.setDob(null);
        invalid.setDocumentType("");
        invalid.setDocumentNumber("x");

        mockMvc.perform(multipart("/api/kyc/submit")
                        .file(documentFront)
                        .file(new MockMultipartFile("data", "data", MediaType.APPLICATION_JSON_VALUE,
                                objectMapper.writeValueAsBytes(invalid)))
                        .with(csrf()))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.errors").isArray())
                .andExpect(jsonPath("$.rejectedValue").doesNotExist());
    }

    @Test
    @WithUserPrincipal(roles = "ROLE_INSTITUTIONAL_USER")
    void submitKycDocuments_FutureDob_Returns400() throws Exception {
        kycSubmissionRequest.setDob(LocalDate.now().plusDays(1));
        mockMvc.perform(multipart("/api/kyc/submit")
                        .file(documentFront)
                        .file(new MockMultipartFile("data", "data", MediaType.APPLICATION_JSON_VALUE,
                                objectMapper.writeValueAsBytes(kycSubmissionRequest)))
                        .with(csrf()))
                .andExpect(status().isBadRequest());
    }

    @Test
    @WithUserPrincipal(roles = "ROLE_INSTITUTIONAL_USER")
    void submitKycDocuments_SpoofedFileRejected_Returns400ProblemJson() throws Exception {
        when(kycService.submitDocuments(any(), any(), any(), any()))
                .thenThrow(new InvalidDocumentException("File content does not match its declared image/PDF format"));

        mockMvc.perform(multipart("/api/kyc/submit")
                        .file(documentFront)
                        .file(new MockMultipartFile("data", "data", MediaType.APPLICATION_JSON_VALUE,
                                objectMapper.writeValueAsBytes(kycSubmissionRequest)))
                        .with(csrf()))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").exists());
    }

    @Test
    @WithUserPrincipal(roles = "ROLE_INSTITUTIONAL_USER")
    void submitKycDocuments_ConflictAndStorageAndSizeFailuresHaveMappedStatuses() throws Exception {
        when(kycService.submitDocuments(any(), any(), any(), any()))
                .thenThrow(new ConflictException("KYC already verified"))
                .thenThrow(new StorageException("storage down /internal/path"))
                .thenThrow(new MaxUploadSizeExceededException(10 * 1024 * 1024));

        for (int expected : new int[]{409, 503, 413}) {
            var result = mockMvc.perform(multipart("/api/kyc/submit")
                            .file(documentFront)
                            .file(new MockMultipartFile("data", "data", MediaType.APPLICATION_JSON_VALUE,
                                    objectMapper.writeValueAsBytes(kycSubmissionRequest)))
                            .with(csrf()))
                    .andExpect(status().is(expected))
                    .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.code").exists())
                    .andReturn();
            if (expected == 503) {
                assert !result.getResponse().getContentAsString().contains("/internal/path");
            }
        }
    }

    @Test
    @WithUserPrincipal(roles = "ROLE_INSTITUTIONAL_USER")
    void getKycStatus_ReturnsCaseStatus() throws Exception {
        when(kycService.getKycStatus(any(UUID.class)))
                .thenReturn(KycStatusResponse.builder().status(KycStatus.VERIFIED)
                        .documents(List.of("documentFront")).caseId(UUID.randomUUID().toString()).build());

        mockMvc.perform(get("/api/kyc/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("VERIFIED"));
    }

    @Test
    void getKycStatus_Unauthenticated_ReturnsUnauthorized() throws Exception {
        mockMvc.perform(get("/api/kyc/status")).andExpect(status().isUnauthorized());
    }

    @Test
    @WithUserPrincipal(roles = "ROLE_INSTITUTIONAL_USER")
    void ownerDocumentDownload_ReturnsPrivateAttachmentStream() throws Exception {
        byte[] bytes = "private-file".getBytes(StandardCharsets.UTF_8);
        when(kycFileService.openForOwner(any(UUID.class), eq("front"), any(UUID.class)))
                .thenReturn(new StorageObjectContent(new ByteArrayInputStream(bytes), "image/png", bytes.length));

        UUID docId = UUID.randomUUID();
        mockMvc.perform(get("/api/kyc/files/{id}/content", docId))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store, private"))
                .andExpect(header().exists(HttpHeaders.CONTENT_DISPOSITION))
                .andExpect(content().bytes(bytes));
    }

    @Test
    void ownerDocumentDownload_Unauthenticated_Returns401() throws Exception {
        mockMvc.perform(get("/api/kyc/files/{id}/content", UUID.randomUUID()))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @WithUserPrincipal(roles = "ROLE_INSTITUTIONAL_USER")
    void ownerDocumentDownload_NotOwnerOrMissing_Returns404ProblemJson() throws Exception {
        when(kycFileService.openForOwner(any(), anyString(), any()))
                .thenThrow(new ResourceNotFoundException("Document not found"));

        mockMvc.perform(get("/api/kyc/files/{id}/content", UUID.randomUUID()))
                .andExpect(status().isNotFound())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON));
    }
}
