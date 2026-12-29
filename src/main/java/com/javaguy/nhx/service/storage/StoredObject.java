package com.javaguy.nhx.service.storage;

public record StoredObject(String objectKey, long sizeBytes, String etag) {
}
