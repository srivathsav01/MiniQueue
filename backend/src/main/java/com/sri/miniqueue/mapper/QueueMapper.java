package com.sri.miniqueue.mapper;

import com.sri.miniqueue.config.DeliveryPolicy;
import com.sri.miniqueue.dto.QueueResponse;
import com.sri.miniqueue.entity.Queue;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class QueueMapper {

    private final DeliveryPolicy deliveryPolicy;

    public QueueResponse toResponse(Queue queue){
        QueueResponse queueResponse = new QueueResponse();
        queueResponse.setId(queue.getId());
        queueResponse.setName(queue.getName());
        queueResponse.setTopicName(queue.getTopic().getName());
        queueResponse.setLeaseSeconds(queue.getLeaseSeconds());
        queueResponse.setEffectiveLeaseSeconds(deliveryPolicy.leaseSecondsFor(queue));
        queueResponse.setMaxRetries(queue.getMaxRetries());
        queueResponse.setEffectiveMaxRetries(deliveryPolicy.maxRetriesFor(queue));
        return queueResponse;
    }
}