package com.sri.miniqueue.service;

import com.sri.miniqueue.dto.DashboardOverviewResponse;
import com.sri.miniqueue.dto.DlqMessageResponse;
import com.sri.miniqueue.dto.QueueStatsResponse;
import com.sri.miniqueue.pagination.PageResponse;

import java.util.List;
import java.util.UUID;

public interface DashboardService {

    DashboardOverviewResponse getOverview();

    List<QueueStatsResponse> getQueueStats();

    /** Newest first. cursor: null for the first page, then the previous page's next_cursor. */
    PageResponse<DlqMessageResponse> getDeadLetterMessages(String cursor, int limit);

    String replayMessage(UUID messageId);
}
