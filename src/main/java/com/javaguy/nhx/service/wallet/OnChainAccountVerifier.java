package com.javaguy.nhx.service.wallet;

import com.hedera.hashgraph.sdk.PublicKey;

public interface OnChainAccountVerifier {
    void verifyAccountKey(String network, String walletAddress, PublicKey publicKey);
}
