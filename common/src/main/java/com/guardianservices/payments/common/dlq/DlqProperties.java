package com.guardianservices.payments.common.dlq;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * {@code payments.dlq.*}. {@code topics} is the whitelist of SOURCE topics this service consumes and may therefore
 * replay (their dead letters live on {@code <topic>.dlq}); nothing else can be read or written through the API.
 */
@ConfigurationProperties(prefix = "payments.dlq")
public record DlqProperties(List<String> topics, @DefaultValue("100") int maxReplay,
                            @DefaultValue("200") int maxPeek) {

    public DlqProperties {
        topics = topics == null ? List.of() : List.copyOf(topics);
    }
}
