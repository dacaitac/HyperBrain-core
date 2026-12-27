package com.hyperbrain.planner.infrastructure;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hyperbrain.planner.application.UserCommandService;
import com.hyperbrain.planner.domain.model.UserCommand;
import com.hyperbrain.shared.features.ConditionalOnAnyFeature;
import com.hyperbrain.shared.features.Feature;
import io.awspring.cloud.sqs.annotation.SqsListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * SQS adapter for the user-command channel (HU-01b slice 2): listens on
 * {@code user-commands.fifo}, deserializes and validates the {@code UserCommand}, then delegates
 * to {@link UserCommandService}. It holds no business logic — dedup by {@code command_id} and the
 * routing live in the application layer, mirroring the sync module's consumers.
 *
 * <p><b>Invalid commands are discarded, not retried.</b> A malformed body, an unknown
 * {@code command_type} or a score outside {@code [0, 100]} is a producer contract violation that
 * no redelivery can fix: it is logged at WARN and acknowledged so it never poisons the DLQ.
 * Failures past validation (DB down, etc.) propagate, so the message is redelivered and
 * eventually redriven to the DLQ.
 *
 * <p>Exists while any feature a command can carry is on; {@link UserCommandService} discards the
 * commands of the ones that are off.
 */
@Component
@ConditionalOnAnyFeature({Feature.REPLAN, Feature.DEVICE_SLEEP, Feature.MANUAL_SLEEP_SCORE})
public class UserCommandConsumer {

    private static final Logger log = LoggerFactory.getLogger(UserCommandConsumer.class);

    private final ObjectMapper objectMapper;
    private final UserCommandService commandService;
    private final UUID defaultUserId;

    public UserCommandConsumer(
        ObjectMapper objectMapper,
        UserCommandService commandService,
        @Value("${app.sync.default-user-id}") UUID defaultUserId
    ) {
        this.objectMapper = objectMapper;
        this.commandService = commandService;
        this.defaultUserId = defaultUserId;
    }

    @SqsListener("${spring.cloud.aws.sqs.queues.user-commands}")
    public void onMessage(String body) {
        UserCommand command;
        try {
            command = objectMapper.readValue(body, UserCommandMessage.class).toDomain();
        } catch (JsonProcessingException | IllegalArgumentException ex) {
            log.warn("Discarding invalid user command (acked, never retried): {}", ex.getMessage());
            return;
        }
        log.info("user command received: {} commandId={} occurredAt={}",
            command.type(), command.commandId(), command.occurredAt());
        commandService.handle(defaultUserId, command);
    }
}
