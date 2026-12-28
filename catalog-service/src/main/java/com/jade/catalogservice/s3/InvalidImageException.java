package com.jade.catalogservice.s3;

/** The upload is not an acceptable image. The message is safe to show to the caller. */
public class InvalidImageException extends IllegalArgumentException {

    public InvalidImageException(String message) {
        super(message);
    }
}
