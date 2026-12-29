package com.jade.catalogservice.platform;

import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.graphql.data.method.annotation.QueryMapping;
import org.springframework.stereotype.Controller;

/**
 * Which build answers. The image sets PLATFORM_REVISION from the release build's verified commit; anything that is not
 * a full commit hash is reported as "unknown", so the query cannot be made to echo other configuration.
 */
@Controller
public class PlatformQuery {

    private static final Pattern COMMIT = Pattern.compile("[0-9a-f]{40}");

    private final String revision;

    public PlatformQuery(@Value("${platform.revision:unknown}") String revision) {
        this.revision = COMMIT.matcher(revision).matches() ? revision : "unknown";
    }

    @QueryMapping
    public String platformRelease() {
        return revision;
    }
}
