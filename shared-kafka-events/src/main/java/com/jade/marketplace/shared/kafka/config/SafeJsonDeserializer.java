package com.jade.marketplace.shared.kafka.config;

import org.apache.kafka.common.errors.SerializationException;
import org.apache.kafka.common.header.Headers;
import org.springframework.kafka.support.JacksonUtils;
import org.springframework.kafka.support.mapping.AbstractJavaTypeMapper;
import org.springframework.kafka.support.serializer.JsonDeserializer;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * JSON value deserializer for event payloads. Identical to Spring's
 * {@link JsonDeserializer} (type taken from the {@code __TypeId__} header, only
 * packages listed in {@code spring.json.trusted.packages} are accepted), except
 * that Jackson is told not to copy the offending payload text into its parse
 * error messages, so a malformed record cannot leak its content into logs or
 * dead-letter exception headers.
 *
 * Intended to be wrapped by {@code ErrorHandlingDeserializer}; see
 * {@link KafkaDlqListenerFactory}.
 */
public class SafeJsonDeserializer extends JsonDeserializer<Object> {

        public SafeJsonDeserializer() {
                super(safeMapper());
        }

        /**
         * Every event is produced with a {@code __TypeId__} header. A record without
         * it is rejected explicitly: otherwise the generic superclass argument would
         * make Jackson fall back to {@code Object}, turning arbitrary JSON into a Map
         * that only fails later (and is then dead-lettered re-serialized, not as the
         * original bytes).
         */
        @Override
        public Object deserialize(String topic, Headers headers, byte[] data) {
                if (data != null && (headers == null
                                || headers.lastHeader(AbstractJavaTypeMapper.DEFAULT_CLASSID_FIELD_NAME) == null)) {
                        throw new SerializationException("Missing required type header on record from topic " + topic);
                }
                return super.deserialize(topic, headers, data);
        }

        private static ObjectMapper safeMapper() {
                ObjectMapper mapper = JacksonUtils.enhancedObjectMapper();
                mapper.getFactory().configure(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION.mappedFeature(), false);
                return mapper;
        }
}
