package com.jade.authservice.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import graphql.analysis.FieldComplexityCalculator;
import graphql.analysis.MaxQueryComplexityInstrumentation;
import graphql.execution.instrumentation.Instrumentation;

/**
 * One root field per authentication request. The proxy's rate limit counts HTTP requests, so without this a single
 * request could carry many aliased login or register calls. A request over the limit is rejected before anything runs.
 *
 * <p>A root field weighs 1000 and every other selected field 1, with a ceiling of 1999: exactly one root field, with
 * up to 999 fields under it (the largest legitimate selection, and local introspection, stay far below). Aliases and
 * fragments are counted as the fields they select. Depth is not limited: this schema has no cycles.
 */
@Configuration
public class OperationLimitConfig {

    static final int ROOT_FIELD_WEIGHT = 1000;
    static final int MAX_COMPLEXITY = 2 * ROOT_FIELD_WEIGHT - 1;

    @Bean
    Instrumentation oneRootFieldPerRequest() {
        FieldComplexityCalculator weigh = (environment, childComplexity) -> {
            String parent = environment.getParentType().getName();
            boolean root = parent.equals("Query") || parent.equals("Mutation");
            return (root ? ROOT_FIELD_WEIGHT : 1) + childComplexity;
        };
        return new MaxQueryComplexityInstrumentation(MAX_COMPLEXITY, weigh);
    }
}
