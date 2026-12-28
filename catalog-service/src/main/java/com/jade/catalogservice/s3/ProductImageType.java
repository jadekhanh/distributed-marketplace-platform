package com.jade.catalogservice.s3;

/** The raster formats accepted for product images. */
public enum ProductImageType {

    JPEG("image/jpeg", "jpg", "JPEG"),
    PNG("image/png", "png", "png");

    private final String contentType;
    private final String extension;
    private final String formatName;

    ProductImageType(String contentType, String extension, String formatName) {
        this.contentType = contentType;
        this.extension = extension;
        this.formatName = formatName;
    }

    public String contentType() {
        return contentType;
    }

    public String extension() {
        return extension;
    }

    /** ImageIO reader name. */
    String formatName() {
        return formatName;
    }
}
