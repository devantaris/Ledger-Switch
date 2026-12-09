package com.ledgerswitch.outbox;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.ExponentialBackOff;

@Configuration
public class KafkaConfig {

    @Bean
    @ConditionalOnProperty(name = "ledgerswitch.outbox.relay.enabled", havingValue = "true", matchIfMissing = true)
    NewTopic paymentEventsTopic(OutboxProperties props) {
        return TopicBuilder.name(props.topic()).partitions(6).replicas(1).build();
    }

    /** Consumer failures are retried with backoff; after that the record is logged and skipped. */
    @Bean
    DefaultErrorHandler kafkaErrorHandler() {
        ExponentialBackOff backOff = new ExponentialBackOff(500, 2.0);
        backOff.setMaxElapsedTime(30_000);
        return new DefaultErrorHandler(backOff);
    }
}
