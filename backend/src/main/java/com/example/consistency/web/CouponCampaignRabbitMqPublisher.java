package com.example.consistency.web;

import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "member-event-consistency.sql.enabled", havingValue = "true", matchIfMissing = true)
public final class CouponCampaignRabbitMqPublisher {

    private final RabbitTemplate rabbitTemplate;
    private final Queue commandQueue;

    public CouponCampaignRabbitMqPublisher(
            RabbitTemplate rabbitTemplate,
            @Qualifier("couponCampaignIssueCommandQueue") Queue commandQueue
    ) {
        this.rabbitTemplate = rabbitTemplate;
        this.commandQueue = commandQueue;
    }

    public void publish(CouponCampaignRabbitMqCommand command) {
        rabbitTemplate.convertAndSend(commandQueue.getName(), command);
    }

    public void publishDlq(CouponCampaignRabbitMqCommand command) {
        rabbitTemplate.convertAndSend(CouponCampaignRabbitMqConfiguration.DLQ_QUEUE, command);
    }
}
