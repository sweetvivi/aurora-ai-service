package com.hub.backend.modules.support.dto;

import java.util.List;

public record SupportLiveInboxResponse(
        List<SupportLiveInboxItemResponse> list,
        long total,
        long queuedCount
) {
}
