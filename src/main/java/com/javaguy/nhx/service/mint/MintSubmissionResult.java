package com.javaguy.nhx.service.mint;

import com.javaguy.nhx.model.dto.response.MintResponse;

public record MintSubmissionResult(MintResponse response, boolean created) {
}
