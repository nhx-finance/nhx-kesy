package com.javaguy.nhx.service.storage;

import java.io.InputStream;

public record StorageObjectContent(InputStream content, String contentType, long sizeBytes) {
}
