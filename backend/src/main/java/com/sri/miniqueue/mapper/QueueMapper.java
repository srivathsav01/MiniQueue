package com.sri.miniqueue.mapper;

import com.sri.miniqueue.dto.QueueResponse;
import com.sri.miniqueue.entity.Queue;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class QueueMapper {

    @Value("${miniqueue.lease.default-seconds:600}")
    private int defaultLeaseSeconds;

    public QueueResponse toResponse(Queue queue){
        QueueResponse queueResponse = new QueueResponse();
        queueResponse.setId(queue.getId());
        queueResponse.setName(queue.getName());
        queueResponse.setTopicName(queue.getTopic().getName());
        queueResponse.setLeaseSeconds(queue.getLeaseSeconds());
        queueResponse.setEffectiveLeaseSeconds(
                queue.getLeaseSeconds() != null ? queue.getLeaseSeconds() : defaultLeaseSeconds);
        return queueResponse;
    }
}