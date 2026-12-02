package com.hub.backend.modules.support.dto;

import java.util.List;

public record SupportPlatformModelsResponse(
        List<SupportPlatformModelItem> models
) {
}
