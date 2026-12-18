package com.sri.miniqueue.serviceImpl;

import com.sri.miniqueue.dto.*;
import com.sri.miniqueue.entity.Message;
import com.sri.miniqueue.entity.Queue;
import com.sri.miniqueue.entity.Topic;
import com.sri.miniqueue.event.BrokerActivityEvent;
import com.sri.miniqueue.event.BrokerEventType;
import com.sri.miniqueue.event.NewMessageEvent;
import com.sri.miniqueue.exception.*;
import com.sri.miniqueue.mapper.MessageMapper;
import com.sri.miniqueue.mapper.QueueMapper;
import com.sri.miniqueue.mapper.TopicMapper;
import com.sri.miniqueue.metrics.BrokerMetrics;
import com.sri.miniqueue.repository.MessageRepository;
import com.sri.miniqueue.repository.PublishRequestRepository;
import com.sri.miniqueue.repository.QueueRepository;
import com.sri.miniqueue.repository.TopicRepository;
import com.sri.miniqueue.service.MessageService;
import com.sri.miniqueue.to.MessageStatus;
import com.sri.miniqueue.utils.ApiKeys;
import com.sri.miniqueue.utils.Names;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.sri.miniqueue.config.DeliveryPolicy;
import java.time.Duration;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import com.sri.miniqueue.pagination.PageCursor;
import com.sri.miniqueue.pagination.PageResponse;

@RequiredArgsConstructor
@Service
public class MessageServiceImpl implements MessageService {

    private final MessageRepository messageRepository;

    private final QueueRepository queueRepository;

    private final TopicRepository topicRepository;

    private final ApplicationEventPublisher eventPublisher;

    private final BrokerMetrics brokerMetrics;

    private final TopicMapper topicMapper;

    private final QueueMapper queueMapper;

    private final MessageMapper messageMapper;



    @Value("${miniqueue.limits.max-payload-bytes:262144}")
    private int maxPayloadBytes;

    private final PublishRequestRepository publishRequests;

    // Printable and header-safe: UUIDs, order ids ("order-42"), "invoice:2026:17"...
    private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("[A-Za-z0-9._:-]{1,200}");

    private final DeliveryPolicy deliveryPolicy;

    /** The queue settings PATCH /queues/{queue} accepts. */
    public static final String LEASE_SECONDS = "lease_seconds";
    public static final String MAX_RETRIES = "max_retries";

    /** Wakes one connected consumer. Fires after commit, so the consumer sees the message as PENDING. */
    private void notifyAvailable(Message msg) {
        String queueName = msg.getQueue().getName();
        eventPublisher.publishEvent(new NewMessageEvent(
                ConsumeResponse.builder().messageId(msg.getId()).queueName(queueName).build(), queueName));
    }

    @Override
    @Transactional
    public Topic createTopic(String rawName) {
        String name = Names.normalize(rawName, "Topic");
        Topic topic = new Topic();
        topic.setName(name);
        try {
            // saveAndFlush, not save: the INSERT runs now, so a duplicate fails inside this
            // try block instead of later at commit, where we could no longer catch it.
            topic = topicRepository.saveAndFlush(topic);
        } catch (DataIntegrityViolationException e) {
            throw new ConflictException("Topic already exists with the name " + name);
        }
        eventPublisher.publishEvent(new BrokerActivityEvent(BrokerEventType.CREATED, "", "New Topic " + name + " created", LocalDateTime.now()));
        return topic;
    }

    @Override
    public List<TopicResponse> getAllTopics() throws CustomException {
        List<Topic> topics = this.topicRepository.findAll();
       return topics.stream().map(topicMapper::toResponse).collect(Collectors.toList());
    }

    @Override
    @Transactional
    public Queue createQueue(String rawName, String rawTopicName) {
        String name = Names.normalize(rawName, "Queue");
        String topicName = Names.normalize(rawTopicName, "Topic");
        Topic topic = topicRepository.findTopicByName(topicName)
                .orElseThrow(() -> new ResourceNotFoundException("No Topic found with the name " + topicName));
        Queue queue = Queue.builder().name(name).topic(topic).build();
        try {
            queue = queueRepository.saveAndFlush(queue);
        } catch (DataIntegrityViolationException e) {
            throw new ConflictException("Queue already exists with the name " + name);
        }
        // Only after the insert succeeded: before, a failed create still registered a gauge.
        brokerMetrics.registerQueueDepthGauge(name, messageRepository);
        eventPublisher.publishEvent(new BrokerActivityEvent(BrokerEventType.CREATED, name, "New Queue " + name + " created for topic " + topicName, LocalDateTime.now()));
        return queue;
    }

    @Override
    public List<QueueResponse> getAllQueues() throws CustomException {
        List<Queue> queues = this.queueRepository.findAll();
        return queues.stream().map(queueMapper::toResponse).collect(Collectors.toList());
    }

    @Override
    @Transactional
    public PublishResponse publishMessage(String rawTopicName, String payload, UUID publisherId, String idempotencyKey) {
        String topicName = Names.normalize(rawTopicName, "Topic");
        if (payload == null) {
            throw new CustomException("payload is required");
        }
        // Count bytes, not characters: "é" is 1 char but 2 bytes, and storage and network pay for bytes.
        int size = payload.getBytes(StandardCharsets.UTF_8).length;
        if (size > maxPayloadBytes) {
            throw new PayloadTooLargeException("Payload is " + size + " bytes; the limit is " + maxPayloadBytes);
        }

        if (idempotencyKey != null) {
            if (publisherId == null) {
                throw new IllegalArgumentException("An idempotent publish needs the publisher's id");
            }
            if (!IDEMPOTENCY_KEY.matcher(idempotencyKey).matches()) {
                throw new CustomException("Idempotency-Key must be 1 to 200 characters from A-Z, a-z, 0-9, '.', '_', ':' and '-'");
            }
            // Topic names cannot contain a newline, so this pairing can never be ambiguous.
            String requestHash = ApiKeys.hash(topicName + "\n" + payload);
            // The claim is the first write in this transaction. If anything below fails (unknown
            // topic, no queues), the rollback releases the key too, so a corrected retry still works.
            if (!publishRequests.claim(publisherId, idempotencyKey, requestHash)) {
                return replayEarlierPublish(publisherId, idempotencyKey, requestHash);
            }
        }

        Topic topic = topicRepository.findTopicByName(topicName)
                .orElseThrow(() -> new ResourceNotFoundException("No Topic found with the name " + topicName));
        List<Queue> queueList = queueRepository.findByTopic(topic);
        if (queueList.isEmpty()) {
            throw new CustomException("No Queues are bound to the topic " + topicName);
        }

        List<UUID> messageIds = new ArrayList<>();
        for (Queue queue : queueList) {
            Message message = new Message();
            message.setPayload(payload);
            message.setQueue(queue);
            message.setStatus(MessageStatus.PENDING);
            Message saved = messageRepository.save(message);
            messageIds.add(saved.getId());

            ConsumeResponse response = ConsumeResponse.builder()
                    .messageId(saved.getId())
                    .payload(saved.getPayload())
                    .queueName(queue.getName())
                    .publishedAt(saved.getPublishedAt())
                    .build();
            eventPublisher.publishEvent(new NewMessageEvent(response, queue.getName()));
            eventPublisher.publishEvent(new BrokerActivityEvent(BrokerEventType.PUBLISHED, queue.getName(),
                    "Message " + saved.getId() + " published to " + queue.getName(), LocalDateTime.now()));
            brokerMetrics.incrementPublished();
        }

        if (idempotencyKey != null) {
            publishRequests.recordMessages(publisherId, idempotencyKey, messageIds);
        }
        return PublishResponse.builder().messageIds(messageIds).duplicate(false).build();
    }

    /** The key was used before: answer with what that publish stored, and store nothing new. */
    private PublishResponse replayEarlierPublish(UUID publisherId, String idempotencyKey, String requestHash) {
        PublishRequestRepository.StoredRequest earlier = publishRequests.find(publisherId, idempotencyKey)
                // Only possible if the hourly cleanup deleted the row in the instant between the
                // claim and this read. The client's retry then succeeds as a fresh publish.
                .orElseThrow(() -> new IllegalStateException("Idempotency key expired while being checked; retry"));
        if (!earlier.requestHash().equals(requestHash)) {
            throw new ConflictException("This Idempotency-Key was already used for a different topic or payload");
        }
        return PublishResponse.builder().messageIds(earlier.messageIds()).duplicate(true).build();
    }

    @Override
    @Transactional(rollbackFor = CustomException.class)
    public ConsumeResponse consumeMessage(String queueName, String consumerId) throws CustomException {
        Optional<Queue> queue = this.queueRepository.findByName(queueName.toLowerCase());
        if(queue.isEmpty()){
            throw new ResourceNotFoundException("No Queue found with the name "+ queueName);
        }
        LocalDateTime now = LocalDateTime.now();
        Optional<Message> message = this.messageRepository.claimNextPending(queue.get().getId(), MessageStatus.PENDING.name(), now);
        if(message.isEmpty()){
            throw new NoMessageAvailableException("No Messages found in the Queue "+queueName);
        }
        Message msg = message.get();
        int leaseSeconds = deliveryPolicy.leaseSecondsFor(queue.get());
        msg.setStatus(MessageStatus.UNACKED);
        msg.setAvailableAt(null); // its backoff, if it had one, is over
        msg.setConsumerId(consumerId);
        msg.setUnackedAt(now);
        msg.setLeaseExpiresAt(now.plusSeconds(leaseSeconds));
        this.messageRepository.save(msg);
        eventPublisher.publishEvent(new BrokerActivityEvent(BrokerEventType.CONSUMED,queueName,"Message "+msg.getId()+" consumed by "+ consumerId,LocalDateTime.now()));
        brokerMetrics.incrementConsumed();
        ConsumeResponse consumeResponse = new ConsumeResponse();
        consumeResponse.setMessageId(msg.getId());
        consumeResponse.setPayload(msg.getPayload());
        consumeResponse.setLeaseSeconds(leaseSeconds);
        consumeResponse.setPublishedAt(msg.getPublishedAt());
        consumeResponse.setQueueName(queueName);
        return consumeResponse;
    }

    @Override
    @Transactional(rollbackFor = CustomException.class)
    public String ackMessage(UUID messageId, String consumerId) throws CustomException{
        Optional<Message> message = this.messageRepository.findByIdForUpdate(messageId);
        if(message.isEmpty()){
            throw new ResourceNotFoundException("No message found with the id "+messageId);
        }
        if(message.get().getStatus()!=MessageStatus.UNACKED){
            throw new ConflictException("The message "+messageId+" is not in unacked state");
        }
        if(!consumerId.equals(message.get().getConsumerId())){
            throw new ConflictException("Invalid Consumer ID "+consumerId);
        }
        Message msg = message.get();
        msg.setStatus(MessageStatus.ACKED);
        msg.setLeaseExpiresAt(null);
        msg.setSettledAt(LocalDateTime.now());
        this.messageRepository.save(msg);
        eventPublisher.publishEvent(new BrokerActivityEvent(BrokerEventType.ACKED,msg.getQueue().getName(),"Message "+msg.getId()+" acked by "+ consumerId,LocalDateTime.now()));
        brokerMetrics.incrementAcked();
        return "Message acknowledged";
    }

    @Override
    @Transactional(rollbackFor = CustomException.class)
    public String nackMessage(UUID messageId, String consumerId, boolean requeue) throws CustomException {
        Optional<Message> message = this.messageRepository.findByIdForUpdate(messageId);
        if(message.isEmpty()){
            throw new ResourceNotFoundException("No message found with the id "+messageId);
        }
        if(message.get().getStatus()!=MessageStatus.UNACKED){
            throw new ConflictException("The message "+messageId+" is not in unacked state");
        }
        if(!consumerId.equals(message.get().getConsumerId())){
            throw new ConflictException("Invalid Consumer ID "+consumerId);
        }
        Message msg = message.get();
        if (requeue) {
            // Count this failed attempt, exactly like the redelivery scheduler does, so a message
            // that keeps failing ends up in the DLQ instead of cycling through PENDING forever.
            int retries = (msg.getRetryCount() != null ? msg.getRetryCount() : 0) + 1;
            msg.setRetryCount(retries);
            msg.setConsumerId(null);
            msg.setUnackedAt(null);
            msg.setLeaseExpiresAt(null);
            if (retries >= deliveryPolicy.maxRetriesFor(msg.getQueue())) {
                msg.setStatus(MessageStatus.DEAD);
                msg.setSettledAt(LocalDateTime.now());
                this.messageRepository.save(msg);
                eventPublisher.publishEvent(new BrokerActivityEvent(BrokerEventType.DEAD, msg.getQueue().getName(),
                        "Message " + msg.getId() + " dead after " + retries + " failed attempts", LocalDateTime.now()));
                brokerMetrics.incrementDead();
                return "Message moved to Dead after " + retries + " failed attempts";
            }
            // Wait before the next attempt, longer after every failure, so a message that fails
            // because something downstream is down doesn't loop straight back into it.
            Duration backoff = deliveryPolicy.backoffAfter(retries);
            msg.setStatus(MessageStatus.PENDING);
            if (backoff.isZero()) {
                msg.setAvailableAt(null);
                notifyAvailable(msg);
            } else {
                // No wake-up now: the release job sends it when the wait is over
                msg.setAvailableAt(LocalDateTime.now().plus(backoff));
            }
            this.messageRepository.save(msg);
            String retryIn = String.format(Locale.ROOT, "%.1fs", backoff.toMillis() / 1000.0);
            eventPublisher.publishEvent(new BrokerActivityEvent(BrokerEventType.NACKED, msg.getQueue().getName(),
                    "Message " + msg.getId() + " nacked by " + consumerId + " (attempt " + retries + "), retry in " + retryIn,
                    LocalDateTime.now()));
            brokerMetrics.incrementNacked();
            return "Message reset to Pending, available again in " + retryIn;
        }
        else {
            msg.setStatus(MessageStatus.DEAD);
            msg.setLeaseExpiresAt(null);
            msg.setSettledAt(LocalDateTime.now());
            int current = msg.getRetryCount() != null ? msg.getRetryCount() : 0;
            msg.setRetryCount(current + 1);
            this.messageRepository.save(msg);
            eventPublisher.publishEvent(new BrokerActivityEvent(BrokerEventType.DEAD,msg.getQueue().getName(),"Message " +msg.getId()+ "set to dead ",LocalDateTime.now()));
            brokerMetrics.incrementDead();
            return "Message set to Dead";
        }
    }

    @Override
    public PageResponse<MessageResponse> getMessagesByQueue(String rawQueueName, String cursor, int limit)
            throws CustomException {
        String queueName = Names.normalize(rawQueueName, "Queue");
        PageCursor after = PageCursor.decode(cursor);
        int pageSize = PageCursor.checkLimit(limit);
        Queue queue = queueRepository.findByName(queueName)
                .orElseThrow(() -> new ResourceNotFoundException("No Queue found with the name " + queueName));
        List<Message> rows = messageRepository.findQueuePage(queue.getId(), after.publishedAt(), after.id(), pageSize + 1);
        return PageResponse.of(rows, pageSize, messageMapper::toResponse);
    }

    @Override
    @Transactional(rollbackFor = CustomException.class)
    public String replayMessage(UUID messageId) {
        Message msg = messageRepository.findByIdForUpdate(messageId)
                .orElseThrow(() -> new ResourceNotFoundException("No message found with id " + messageId));
        if (msg.getStatus() != MessageStatus.DEAD) {
            throw new ConflictException("Only DEAD messages can be replayed");
        }
        msg.setStatus(MessageStatus.PENDING);
        msg.setConsumerId(null);
        msg.setUnackedAt(null);
        msg.setLeaseExpiresAt(null);
        msg.setAvailableAt(null);
        msg.setSettledAt(null);
        // A replay is an operator's decision, usually after fixing the cause: give it a full
        // set of attempts again, like SQS redrive does
        msg.setRetryCount(0);
        messageRepository.save(msg);
        eventPublisher.publishEvent(new BrokerActivityEvent(BrokerEventType.REPLAYED, msg.getQueue().getName(),
                "Message " + msg.getId() + " replayed from DLQ", LocalDateTime.now()));
        notifyAvailable(msg);
        return "Reset Message " + messageId + " to PENDING";
    }

    @Override
    @Transactional(rollbackFor = CustomException.class)
    public int heartbeat(UUID messageId, String consumerId) throws CustomException {
        Message msg = this.messageRepository.findByIdForUpdate(messageId)
                .orElseThrow(() -> new ResourceNotFoundException("No message found with the id " + messageId));
        if (msg.getStatus() != MessageStatus.UNACKED) {
            throw new ConflictException("The message " + messageId + " is not in unacked state");
        }
        if (!consumerId.equals(msg.getConsumerId())) {
            throw new ConflictException("Invalid Consumer ID " + consumerId);
        }
        int leaseSeconds = deliveryPolicy.leaseSecondsFor(msg.getQueue());
        msg.setLeaseExpiresAt(LocalDateTime.now().plusSeconds(leaseSeconds));
        this.messageRepository.save(msg);
        return leaseSeconds;
    }


    @Override
    @Transactional(rollbackFor = CustomException.class)
    public Queue updateQueueLease(String queueName, Integer leaseSeconds) throws CustomException {
        return updateQueue(queueName, Collections.singletonMap(LEASE_SECONDS, leaseSeconds));
    }

    /**
     * Changes only the settings present in the map; a null value resets that setting to the
     * broker default. Everything is checked before anything is written, so a request with one
     * bad value changes nothing.
     */
    @Override
    @Transactional(rollbackFor = CustomException.class)
    public Queue updateQueue(String rawQueueName, Map<String, Integer> settings) throws CustomException {
        String queueName = Names.normalize(rawQueueName, "Queue");
        if (settings.isEmpty()) {
            throw new CustomException("Send at least one of " + LEASE_SECONDS + ", " + MAX_RETRIES);
        }
        for (Map.Entry<String, Integer> setting : settings.entrySet()) {
            Integer value = setting.getValue();
            switch (setting.getKey()) {
                case LEASE_SECONDS -> requireRange(LEASE_SECONDS, value,
                        DeliveryPolicy.MIN_LEASE_SECONDS, DeliveryPolicy.MAX_LEASE_SECONDS);
                case MAX_RETRIES -> requireRange(MAX_RETRIES, value,
                        DeliveryPolicy.MIN_MAX_RETRIES, DeliveryPolicy.MAX_MAX_RETRIES);
                default -> throw new CustomException("Unknown queue setting '" + setting.getKey()
                        + "'; use " + LEASE_SECONDS + " or " + MAX_RETRIES);
            }
        }
        Queue queue = this.queueRepository.findByName(queueName)
                .orElseThrow(() -> new ResourceNotFoundException("No Queue found with the name " + queueName));
        if (settings.containsKey(LEASE_SECONDS)) {
            queue.setLeaseSeconds(settings.get(LEASE_SECONDS));
        }
        if (settings.containsKey(MAX_RETRIES)) {
            // Applies from the next failure on: a message already past the new limit goes to
            // the DLQ the next time it fails, not retroactively
            queue.setMaxRetries(settings.get(MAX_RETRIES));
        }
        return this.queueRepository.save(queue);
    }

    private static void requireRange(String name, Integer value, int min, int max) {
        if (value != null && (value < min || value > max)) {
            throw new CustomException(name + " must be between " + min + " and " + max + ", or null for the default");
        }
    }
}
