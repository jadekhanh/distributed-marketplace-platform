package com.jade.marketplace.shared.kafka.config;

import java.sql.SQLRecoverableException;
import java.sql.SQLTransientException;

import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.kafka.support.ExponentialBackOffWithMaxRetries;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.util.backoff.BackOff;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.serializer.ErrorHandlingDeserializer;
import org.springframework.util.backoff.FixedBackOff;

import com.jade.marketplace.shared.kafka.KafkaTopics;

/**
 * Shared Kafka listener factory with retry + dead-letter routing.
 *
 * Two failure classes are handled differently:
 * <ul>
 * <li><b>Business failures</b> (the listener throws): retried
 * {@value #MAX_RETRIES} more times, {@value #RETRY_INTERVAL_MS} ms apart, then
 * the event is published to {@link KafkaTopics#DEAD_LETTER} as JSON.</li>
 * <li><b>Unrecoverable records</b> (value cannot be deserialized: bad JSON,
 * missing/unsupported type header, untrusted class; or cannot be converted to
 * the listener's parameter type): never retried. The value deserializer is
 * wrapped in {@link ErrorHandlingDeserializer}, so such a record reaches the
 * error handler instead of failing inside the Kafka consumer's poll() (which
 * would re-fetch the same offset forever), and the original <b>raw bytes</b> are
 * published to the dead-letter topic.</li>
 * </ul>
 * A record is only considered handled once the dead-letter publication has been
 * acknowledged by the broker; if that fails the offset is not committed and the
 * record is retried.
 */
public final class KafkaDlqListenerFactory {

        private static final long RETRY_INTERVAL_MS = 1000L;
        private static final long MAX_RETRIES = 2L;
        private static final Duration DLQ_SEND_TIMEOUT = Duration.ofSeconds(10);

        private KafkaDlqListenerFactory() {
        }

        public static ConcurrentKafkaListenerContainerFactory<String, Object> create(
                        ConsumerFactory<String, Object> consumerFactory,
                        KafkaTemplate<String, Object> kafkaTemplate) {
                ConcurrentKafkaListenerContainerFactory<String, Object> factory = new ConcurrentKafkaListenerContainerFactory<>();
                factory.setConsumerFactory(withErrorHandlingDeserializer(consumerFactory));

                // first match wins: byte[] values (records that could not be deserialized) use a template with
                // the same producer settings but a raw byte[] value serializer; everything else the JSON one.
                Map<Class<?>, KafkaOperations<?, ?>> templates = new LinkedHashMap<>();
                ProducerFactory<String, Object> producerFactory = kafkaTemplate.getProducerFactory();
                if (producerFactory != null) {
                        @SuppressWarnings("unchecked")
                        ProducerFactory<String, byte[]> rawProducerFactory = (ProducerFactory<String, byte[]>) (ProducerFactory<?, ?>) producerFactory
                                        .copyWithConfigurationOverride(Map.of(
                                                        ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG,
                                                        ByteArraySerializer.class));
                        templates.put(byte[].class, new KafkaTemplate<>(rawProducerFactory));
                }
                templates.put(Object.class, kafkaTemplate);

                DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(templates,
                                (record, exception) -> new TopicPartition(KafkaTopics.DEAD_LETTER,
                                                Objects.requireNonNull(record).partition()));
                recoverer.setFailIfSendResultIsError(true);
                recoverer.setWaitForSendResultTimeout(DLQ_SEND_TIMEOUT);

                DefaultErrorHandler errorHandler = new DefaultErrorHandler(recoverer,
                                new FixedBackOff(RETRY_INTERVAL_MS, MAX_RETRIES));
                // Infrastructure failures (database down, deadlock, lock timeout) say nothing about the event itself.
                // Retry them for minutes with backoff, so a short outage does not dead-letter a valid checkout step.
                errorHandler.setBackOffFunction((record, exception) -> isTransient(exception) ? transientBackOff() : null);
                factory.setCommonErrorHandler(errorHandler);
                return factory;
        }

        static boolean isTransient(Throwable failure) {
                for (Throwable t = failure; t != null; t = t.getCause() == t ? null : t.getCause()) {
                        if (t instanceof TransientDataAccessException || t instanceof RecoverableDataAccessException
                                        || t instanceof DataAccessResourceFailureException
                                        || t instanceof CannotCreateTransactionException
                                        || t instanceof SQLTransientException || t instanceof SQLRecoverableException) {
                                return true;
                        }
                }
                return false;
        }

        /** 1 s doubling to 30 s, 20 retries (about eight minutes), then the dead-letter topic. */
        private static BackOff transientBackOff() {
                ExponentialBackOffWithMaxRetries backOff = new ExponentialBackOffWithMaxRetries(20);
                backOff.setInitialInterval(1000L);
                backOff.setMultiplier(2.0);
                backOff.setMaxInterval(30_000L);
                return backOff;
        }

        /**
         * Copy of the given consumer factory whose value deserializer is
         * {@link ErrorHandlingDeserializer} delegating to {@link SafeJsonDeserializer}.
         * Trusted packages and every other consumer property are inherited unchanged.
         */
        static ConsumerFactory<String, Object> withErrorHandlingDeserializer(
                        ConsumerFactory<String, Object> consumerFactory) {
                Map<String, Object> props = new HashMap<>(consumerFactory.getConfigurationProperties());
                props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ErrorHandlingDeserializer.class);
                props.put(ErrorHandlingDeserializer.VALUE_DESERIALIZER_CLASS, SafeJsonDeserializer.class);
                return new DefaultKafkaConsumerFactory<>(props);
        }
}
