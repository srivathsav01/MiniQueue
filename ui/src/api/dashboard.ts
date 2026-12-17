import type { ApiResponse, DashboardOverview, DlqMessage, Page, QueueStats } from "../types/dashboard";
import apiClient from "./client";

function getOverview(): Promise<DashboardOverview> {
    return apiClient.get<ApiResponse<DashboardOverview>>("/api/v1/dashboard/overview").then((response) => response.data.response_body);
}

function getQueueStats(): Promise<QueueStats[]> {
    return apiClient.get<ApiResponse<QueueStats[]>>("/api/v1/dashboard/queues").then((response) => response.data.response_body);
}

/** cursor: omit for the newest page, then pass the previous page's next_cursor. */
function getDlqMessages(cursor?: string): Promise<Page<DlqMessage>> {
    return apiClient
        .get<ApiResponse<Page<DlqMessage>>>("/api/v1/dashboard/dlq", { params: { cursor } })
        .then((response) => response.data.response_body);
}

function replayDlqMessage(messageId: string): Promise<String> {
    return apiClient.post<ApiResponse<String>>(`/api/v1/dashboard/dlq/${messageId}/replay`).then((response) => response.data.response_body);
}

export {
    getOverview,
    getQueueStats,
    getDlqMessages,
    replayDlqMessage,
};