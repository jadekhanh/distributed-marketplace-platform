package com.jade.catalogservice.s3;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.Iterator;
import java.util.concurrent.Semaphore;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.MemoryCacheImageInputStream;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Accepts a file only if it really is a JPEG or PNG: the leading bytes, the declared content type and a full decode
 * must agree. Size is checked in bytes before anything is read and in pixels before anything is decoded, and only
 * two images are decoded at a time, so memory use is bounded.
 */
@Component
public class ProductImageValidator {

    private static final byte[] PNG_SIGNATURE = { (byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n' };
    private static final byte[] JPEG_SIGNATURE = { (byte) 0xff, (byte) 0xd8, (byte) 0xff };

    private final long maxBytes;
    private final long maxPixels;
    private final int maxDimension;
    private final Semaphore decoders = new Semaphore(2);

    public ProductImageValidator(@Value("${catalog.image.max-bytes:5242880}") long maxBytes,
            @Value("${catalog.image.max-pixels:12000000}") long maxPixels,
            @Value("${catalog.image.max-dimension:8000}") int maxDimension) {
        this.maxBytes = maxBytes;
        this.maxPixels = maxPixels;
        this.maxDimension = maxDimension;
    }

    public long maxBytes() {
        return maxBytes;
    }

    /** Returns the detected type, or throws {@link InvalidImageException}. */
    public ProductImageType validate(byte[] bytes, String declaredContentType) {
        if (bytes.length == 0) {
            throw new InvalidImageException("Image file is required");
        }
        if (bytes.length > maxBytes) {
            throw new InvalidImageException("Image file is too large");
        }
        ProductImageType type = detect(bytes);
        if (!type.contentType().equalsIgnoreCase(declaredContentType)) {
            throw new InvalidImageException("Declared content type does not match the file");
        }
        decoders.acquireUninterruptibly();
        try {
            decode(bytes, type);
        } finally {
            decoders.release();
        }
        return type;
    }

    private static ProductImageType detect(byte[] bytes) {
        if (startsWith(bytes, PNG_SIGNATURE)) {
            return ProductImageType.PNG;
        }
        if (startsWith(bytes, JPEG_SIGNATURE)) {
            return ProductImageType.JPEG;
        }
        throw new InvalidImageException("Only JPEG and PNG images are accepted");
    }

    private static boolean startsWith(byte[] bytes, byte[] prefix) {
        return bytes.length >= prefix.length && Arrays.equals(bytes, 0, prefix.length, prefix, 0, prefix.length);
    }

    private void decode(byte[] bytes, ProductImageType type) {
        Iterator<ImageReader> readers = ImageIO.getImageReadersByFormatName(type.formatName());
        ImageReader reader = readers.next();
        boolean[] warned = new boolean[1];
        try (ImageInputStream input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            reader.setInput(input, true, true);
            reader.addIIOReadWarningListener((source, warning) -> warned[0] = true);
            int width = reader.getWidth(0);
            int height = reader.getHeight(0);
            if (width < 1 || height < 1 || width > maxDimension || height > maxDimension
                    || (long) width * height > maxPixels) {
                throw new InvalidImageException("Image dimensions are too large");
            }
            reader.read(0);
        } catch (InvalidImageException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            throw new InvalidImageException("Image file is damaged or unreadable");
        } finally {
            reader.dispose();
        }
        // the JPEG reader only warns about a truncated file
        if (warned[0]) {
            throw new InvalidImageException("Image file is damaged or unreadable");
        }
    }
}
