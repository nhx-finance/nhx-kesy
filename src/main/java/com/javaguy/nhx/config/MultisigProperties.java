package com.javaguy.nhx.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayList;
import java.util.List;

@Configuration
@ConfigurationProperties(prefix = "multisig")
public class MultisigProperties {
    private String accountId = "";
    private List<String> keyList = new ArrayList<>();
    private String network = "testnet";
    private Api api = new Api();

    public String getAccountId() {
        return accountId;
    }

    public void setAccountId(String accountId) {
        this.accountId = accountId;
    }

    public List<String> getKeyList() {
        return keyList;
    }

    public void setKeyList(List<String> keyList) {
        this.keyList = keyList != null ? keyList : new ArrayList<>();
    }

    public String getNetwork() {
        return network;
    }

    public void setNetwork(String network) {
        this.network = network;
    }

    public Api getApi() {
        return api;
    }

    public void setApi(Api api) {
        this.api = api != null ? api : new Api();
    }

    public static class Api {
        private String url = "http://localhost:8082";

        public String getUrl() {
            return url;
        }

        public void setUrl(String url) {
            this.url = url;
        }
    }
}
