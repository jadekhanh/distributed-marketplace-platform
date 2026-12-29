package com.jade.catalogservice.platform;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.graphql.GraphQlTest;
import org.springframework.graphql.test.tester.GraphQlTester;
import org.springframework.test.context.TestPropertySource;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The revision query, with a synthetic revision. */
@GraphQlTest(PlatformQuery.class)
@TestPropertySource(properties = {"PLATFORM_REVISION=0123456789abcdef0123456789abcdef01234567",
        "spring.graphql.schema.introspection.enabled=false"})  // as in the production overlay
class PlatformQueryTest {

    @Autowired GraphQlTester graphQl;

    @Test
    void reportsTheRevisionTheImageWasBuiltFrom() {
        graphQl.document("{ platformRelease }").execute()
                .path("platformRelease").entity(String.class).isEqualTo("0123456789abcdef0123456789abcdef01234567");
    }

    /** The deployment's readiness check asks each service for {@code __typename} with introspection off. */
    @Test
    void theTypeNameStillAnswersWithIntrospectionOff() {
        graphQl.document("{ __typename }").execute().path("__typename").entity(String.class).isEqualTo("Query");
        graphQl.document("{ __schema { queryType { name } } }").execute().errors()
                .satisfy(errors -> assertEquals(1, errors.size()));
    }

    @Test
    void anythingThatIsNotACommitHashIsNotEchoed() {
        for (String value : new String[] {"", "unknown", "jdbc:mysql://secret-host", "A".repeat(40)}) {
            assertEquals("unknown", new PlatformQuery(value).platformRelease());
        }
    }
}
