package com.xinxi.ecom.inventory.config;

import com.xinxi.ecom.commons.event.EventEnvelope;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;

/**
 * Keeps the Spring Kafka default retry behaviour (ten attempts, no dead letter topic) and logs the
 * event id and the aggregate id when the retries are exhausted or when a record cannot be deserialized.
 */
@Configuration
public class KafkaErrorHandlerConfig {

    private static final Logger log = LoggerFactory.getLogger(KafkaErrorHandlerConfig.class);

    @Bean
    public CommonErrorHandler kafkaErrorHandler() {
        return new DefaultErrorHandler(KafkaErrorHandlerConfig::recover, new FixedBackOff(0L, 9L));
    }

    private static void recover(ConsumerRecord<?, ?> record, Exception exception) {
        Object value = record.value();
        if (value instanceof EventEnvelope<?> event) {
            log.error("Event {} of type {} (aggregate {}) on topic {} could not be processed and was skipped",
                    event.eventId(), event.eventType(), event.aggregateId(), record.topic(), exception);
        } else {
            log.error("Record at offset {} of topic {} could not be processed and was skipped",
                    record.offset(), record.topic(), exception);
        }
    }
}
