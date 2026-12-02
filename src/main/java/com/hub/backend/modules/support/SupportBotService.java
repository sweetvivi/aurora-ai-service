package com.hub.backend.modules.support;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hub.backend.common.exception.InvalidRequestException;
import com.hub.backend.common.exception.LlmInvocationException;
import com.hub.backend.common.exception.NotFoundException;
import com.hub.backend.infra.llm.OpenAiCompatibleModelCatalogClient;
import com.hub.backend.infra.llm.ProviderCredentials;
import com.hub.backend.infra.llm.dto.UpstreamModel;
import com.hub.backend.modules.agent.AgentService;
import com.hub.backend.modules.agent.dto.AgentAdminRequest;
import com.hub.backend.modules.agent.dto.AgentResponse;
import com.hub.backend.modules.agent.entity.AgentEntity;
import com.hub.backend.modules.agent.repository.AgentRepository;
import com.hub.backend.modules.support.dto.SupportBotConfigResponse;
import com.hub.backend.modules.support.dto.SupportBotConfigUpdateRequest;
import com.hub.backend.modules.support.dto.SupportFaqItemResponse;
import com.hub.backend.modules.support.dto.SupportPlatformModelItem;
import com.hub.backend.modules.support.dto.SupportPlatformModelsRequest;
import com.hub.backend.modules.support.dto.SupportPlatformModelsResponse;
import com.hub.backend.modules.support.dto.SupportWidgetConfigResponse;
import com.hub.backend.modules.support.entity.SupportBotConfigEntity;
import com.hub.backend.modules.support.entity.SupportFaqEntity;
import com.hub.backend.modules.support.repository.SupportBotConfigRepository;
import com.hub.backend.modules.support.repository.SupportFaqRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.ZoneId;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

@Service
@Transactional(readOnly = true)
public class SupportBotService {

    private final SupportBotConfigRepository configs;
    private final SupportFaqRepository faqs;
    private final AgentRepository agents;
    private final AgentService agentService;
    private final SupportScheduleEvaluator scheduleEvaluator;
    private final OpenAiCompatibleModelCatalogClient modelCatalogClient;
    private final ObjectMapper objectMapper;

    public SupportBotService(SupportBotConfigRepository configs,
                             SupportFaqRepository faqs,
                             AgentRepository agents,
                             AgentService agentService,
                             SupportScheduleEvaluator scheduleEvaluator,
                             OpenAiCompatibleModelCatalogClient modelCatalogClient,
                             ObjectMapper objectMapper) {
        this.configs = configs;
        this.faqs = faqs;
        this.agents = agents;
        this.agentService = agentService;
        this.scheduleEvaluator = scheduleEvaluator;
        this.modelCatalogClient = modelCatalogClient;
        this.objectMapper = objectMapper;
    }

    public SupportWidgetConfigResponse widgetConfig(Long siteId) {
        return widgetConfig(siteId, null, null, null, null);
    }

    /**
     * @param humanStatus 当前用户人工状态；匿名传 {@code AI_ACTIVE}
     * @param nextOpenAt 非营业时下次可服务 ISO 时间；可空
     * @param queuePosition 排队位次；可空
     * @param statusMessage 对用户展示的状态文案；可空
     */
    public SupportWidgetConfigResponse widgetConfig(Long siteId,
                                                    String humanStatus,
                                                    String nextOpenAt,
                                                    Integer queuePosition,
                                                    String statusMessage) {
        SupportBotConfigEntity config = requireConfig(siteId);
        AgentEntity agent = requireAgent();
        List<SupportFaqItemResponse> faqItems = faqs
                .findBySiteIdAndEnabledTrueOrderBySortOrderAscIdAsc(config.getSiteId())
                .stream()
                .map(this::toFaqItem)
                .toList();
        boolean online = config.isEnabled() && isOnlineNow(config);
        boolean humanAvailable = config.isHumanEnabled() && isHumanWithinBusinessHours(config);
        String resolvedStatus = humanStatus == null || humanStatus.isBlank()
                ? SupportHumanStatus.AI_ACTIVE.name()
                : humanStatus;
        String resolvedNextOpen = nextOpenAt;
        if (resolvedNextOpen == null && config.isHumanEnabled() && !humanAvailable) {
            resolvedNextOpen = scheduleEvaluator
                    .nextOpenAt(
                            config.getHumanScheduleJson(),
                            config.getHumanTimezone(),
                            java.time.ZonedDateTime.now(
                                    java.time.ZoneId.of(
                                            config.getHumanTimezone() == null || config.getHumanTimezone().isBlank()
                                                    ? "Asia/Shanghai"
                                                    : config.getHumanTimezone())))
                    .map(instant -> instant.toOffsetDateTime().toString())
                    .orElse(null);
        }
        return new SupportWidgetConfigResponse(
                config.isEnabled(),
                online,
                config.getOnlineMode(),
                config.getHomeTitle(),
                config.getWelcomeTitle(),
                config.getWelcomeDescription(),
                config.getBrandName(),
                config.getBrandColor(),
                agent.getSn(),
                agent.getChatPrologue() == null ? "" : agent.getChatPrologue(),
                agent.getName(),
                agent.getIconUrl() == null ? "" : agent.getIconUrl(),
                faqItems,
                Math.max(0, config.getQuickChipLimit()),
                config.isHumanEnabled(),
                humanAvailable,
                resolvedStatus,
                resolvedNextOpen,
                queuePosition,
                config.getHumanOfflineMessage(),
                statusMessage);
    }

    public SupportBotConfigResponse adminConfig(Long siteId) {
        SupportBotConfigEntity config = requireConfig(siteId);
        AgentEntity agent = requireAgent();
        AgentResponse detail = agentService.detailAdmin(agent.getId());
        return toConfigResponse(config, agent, detail);
    }

    @Transactional
    public SupportBotConfigResponse updateConfig(Long siteId, SupportBotConfigUpdateRequest request) {
        SupportBotConfigEntity config = requireConfig(siteId);
        AgentEntity agent = requireAgent();

        if (request.enabled() != null) {
            config.setEnabled(request.enabled());
        }
        if (request.onlineMode() != null && !request.onlineMode().isBlank()) {
            String mode = request.onlineMode().strip().toUpperCase(Locale.ROOT);
            if (!SupportConstants.ONLINE_ALWAYS.equals(mode)
                    && !SupportConstants.ONLINE_SCHEDULED.equals(mode)) {
                throw new InvalidRequestException("在线模式只能是 ALWAYS（始终在线）或 SCHEDULED（按计划）");
            }
            config.setOnlineMode(mode);
        }
        if (request.timezone() != null && !request.timezone().isBlank()) {
            try {
                ZoneId.of(request.timezone().strip());
            } catch (Exception exception) {
                throw new InvalidRequestException("时区无效，请使用如 Asia/Shanghai 的标准时区");
            }
            config.setTimezone(request.timezone().strip());
        }
        if (request.scheduleJson() != null) {
            config.setScheduleJson(request.scheduleJson().isBlank() ? null : request.scheduleJson());
        }
        if (request.welcomeTitle() != null) {
            config.setWelcomeTitle(blankToDefault(request.welcomeTitle(), "欢迎"));
        }
        if (request.welcomeDescription() != null) {
            config.setWelcomeDescription(blankToDefault(request.welcomeDescription(),
                    "有问题随时问我，也可以转人工处理。"));
        }
        if (request.homeTitle() != null) {
            config.setHomeTitle(blankToDefault(request.homeTitle(), "AI 助手"));
        }
        if (request.brandName() != null) {
            config.setBrandName(blankToDefault(request.brandName(), "AI 客服"));
        }
        if (request.brandColor() != null && !request.brandColor().isBlank()) {
            config.setBrandColor(request.brandColor().strip());
        }
        // null = 不改；"" = 清除；非空 = 覆盖。
        if (request.platformBaseUrl() != null) {
            config.setPlatformBaseUrl(normalizeBaseUrl(request.platformBaseUrl()));
        }
        // 密钥永不经 GET 回显。
        if (request.platformApiKey() != null) {
            String key = request.platformApiKey().strip();
            config.setPlatformApiKey(key.isEmpty() ? null : key);
        }
        if (request.platformModelKey() != null) {
            String modelKey = request.platformModelKey().strip();
            config.setPlatformModelKey(modelKey.isEmpty() ? null : modelKey);
        }
        if (request.quickChipLimit() != null) {
            int value = request.quickChipLimit();
            if (value < 0 || value > 20) {
                throw new InvalidRequestException("快捷信息条数需在 0–20 之间");
            }
            config.setQuickChipLimit(value);
        }
        applyHumanConfig(config, request);
        if (config.isEnabled()) {
            if (config.getPlatformBaseUrl() == null || config.getPlatformBaseUrl().isBlank()) {
                throw new InvalidRequestException("启用客服前请填写请求基地址");
            }
            if (config.getPlatformApiKey() == null || config.getPlatformApiKey().isBlank()) {
                throw new InvalidRequestException("启用客服前请配置平台 API Key");
            }
            if (config.getPlatformModelKey() == null || config.getPlatformModelKey().isBlank()) {
                throw new InvalidRequestException("启用客服前请用平台 Key 拉取并选择对话模型（不会使用站点默认模型）");
            }
        }
        configs.save(config);

        // 客服模型只认 platform_model_key；清空智能体上的站点模型绑定，避免误用站点默认。
        boolean touchAgent = request.agentName() != null
                || request.agentIconUrl() != null
                || request.systemPrompt() != null
                || request.chatPrologue() != null
                || request.platformModelKey() != null;
        if (touchAgent) {
            AgentAdminRequest adminRequest = new AgentAdminRequest(
                    null, null, null, null, null, null, null, null,
                    request.agentName(),
                    null,
                    request.agentIconUrl(),
                    request.systemPrompt(),
                    request.chatPrologue(),
                    null, null, null, null, null, null, null, null, null, null, null, null,
                    null,
                    List.of(),
                    null,
                    null, null, null, null);
            agentService.updateAdmin(agent.getId(), adminRequest);
        }

        AgentEntity refreshed = requireAgent();
        AgentResponse detail = agentService.detailAdmin(refreshed.getId());
        return toConfigResponse(config, refreshed, detail);
    }

    /**
     * 用客服平台基地址 + Key 调上游 {@code GET /models}；不读站点模型目录。
     */
    public SupportPlatformModelsResponse listPlatformModels(Long siteId,
                                                            SupportPlatformModelsRequest request) {
        SupportBotConfigEntity config = requireConfig(siteId);
        String baseUrl = firstNonBlank(
                request == null ? null : request.platformBaseUrl(),
                config.getPlatformBaseUrl());
        String apiKey = firstNonBlank(
                request == null ? null : request.platformApiKey(),
                config.getPlatformApiKey());
        if (baseUrl == null) {
            throw new InvalidRequestException("请先填写请求基地址");
        }
        if (apiKey == null) {
            throw new InvalidRequestException("请先填写平台 API Key");
        }
        ProviderCredentials credentials = new ProviderCredentials(
                "OPENAI_COMPATIBLE",
                normalizeBaseUrl(baseUrl),
                apiKey.strip(),
                null,
                null,
                null);
        List<UpstreamModel> upstream;
        try {
            upstream = modelCatalogClient.listModels(credentials);
        } catch (LlmInvocationException exception) {
            throw new InvalidRequestException("拉取上游模型失败：" + exception.getMessage());
        }
        List<SupportPlatformModelItem> items = upstream.stream()
                .filter(item -> item.id() != null && !item.id().isBlank())
                .sorted(Comparator.comparing(UpstreamModel::id, String.CASE_INSENSITIVE_ORDER))
                .map(item -> new SupportPlatformModelItem(item.id(), item.ownedBy()))
                .toList();
        return new SupportPlatformModelsResponse(items);
    }

    public AgentEntity requireAgent() {
        return agents.findFirstBySnAndStatus(SupportConstants.AGENT_SN, AgentEntity.STATUS_ACTIVE)
                .orElseThrow(() -> new NotFoundException("客服机器人未初始化，请执行数据库迁移"));
    }

    private static final String USER_BUSY_MESSAGE = "系统繁忙，当前暂时无法回答您的问题";

    /**
     * 客服上游基地址 + API Key（均由管理端配置）。
     * 缺配时对终端用户返回统一繁忙文案，不暴露运维细节。
     */
    public PlatformCredential requirePlatformCredential(SupportBotConfigEntity config) {
        String baseUrl = config.getPlatformBaseUrl();
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new InvalidRequestException(USER_BUSY_MESSAGE);
        }
        String key = config.getPlatformApiKey();
        if (key == null || key.isBlank()) {
            throw new InvalidRequestException(USER_BUSY_MESSAGE);
        }
        return new PlatformCredential(baseUrl.strip(), key.strip());
    }

    /** 客服必须手选平台模型；禁止回退站点默认模型。 */
    public String requirePlatformModelKey(SupportBotConfigEntity config) {
        String modelKey = config.getPlatformModelKey();
        if (modelKey == null || modelKey.isBlank()) {
            throw new InvalidRequestException(USER_BUSY_MESSAGE);
        }
        return modelKey.strip();
    }

    public record PlatformCredential(String baseUrl, String apiKey) {
    }

    public SupportBotConfigEntity requireConfig(Long siteId) {
        if (siteId != null) {
            return configs.findFirstBySiteId(siteId)
                    .or(configs::findFirstByOrderByIdAsc)
                    .orElseGet(() -> createDefault(siteId));
        }
        return configs.findFirstByOrderByIdAsc()
                .orElseGet(() -> createDefault(null));
    }

    @Transactional
    protected SupportBotConfigEntity createDefault(Long siteId) {
        SupportBotConfigEntity entity = new SupportBotConfigEntity();
        entity.setSiteId(siteId);
        entity.setAgentSn(SupportConstants.AGENT_SN);
        return configs.save(entity);
    }

    public boolean isOnlineNow(SupportBotConfigEntity config) {
        if (!SupportConstants.ONLINE_SCHEDULED.equalsIgnoreCase(config.getOnlineMode())) {
            return true;
        }
        return scheduleEvaluator.withinBusinessHours(config.getScheduleJson(), config.getTimezone());
    }

    /** 人工通道是否处于配置的营业时段（不含坐席在线态；Batch B 再组合）。 */
    public boolean isHumanWithinBusinessHours(SupportBotConfigEntity config) {
        return scheduleEvaluator.withinBusinessHours(
                config.getHumanScheduleJson(),
                config.getHumanTimezone());
    }

    private void applyHumanConfig(SupportBotConfigEntity config, SupportBotConfigUpdateRequest request) {
        if (request.humanEnabled() != null) {
            config.setHumanEnabled(request.humanEnabled());
        }
        if (request.humanTimezone() != null && !request.humanTimezone().isBlank()) {
            try {
                ZoneId.of(request.humanTimezone().strip());
            } catch (Exception exception) {
                throw new InvalidRequestException("人工客服时区无效，请使用如 Asia/Shanghai 的标准时区");
            }
            config.setHumanTimezone(request.humanTimezone().strip());
        }
        if (request.humanScheduleJson() != null) {
            String json = request.humanScheduleJson().isBlank() ? null : request.humanScheduleJson().strip();
            if (json != null) {
                validateScheduleJson(json);
            }
            config.setHumanScheduleJson(json);
        }
        if (request.humanOfflineMessage() != null) {
            config.setHumanOfflineMessage(blankToDefault(
                    request.humanOfflineMessage(), SupportConstants.DEFAULT_HUMAN_OFFLINE_MESSAGE));
        }
        if (request.humanBusyMessage() != null) {
            config.setHumanBusyMessage(blankToDefault(
                    request.humanBusyMessage(), SupportConstants.DEFAULT_HUMAN_BUSY_MESSAGE));
        }
        if (request.humanMaxConcurrentDefault() != null) {
            int value = request.humanMaxConcurrentDefault();
            if (value < 1 || value > 50) {
                throw new InvalidRequestException("坐席默认并发需在 1–50 之间");
            }
            config.setHumanMaxConcurrentDefault(value);
        }
        if (request.reopenToAiOnClose() != null) {
            config.setReopenToAiOnClose(request.reopenToAiOnClose());
        }
        if (request.queueEtaEnabled() != null) {
            config.setQueueEtaEnabled(request.queueEtaEnabled());
        }
    }

    private void validateScheduleJson(String json) {
        try {
            objectMapper.readTree(json);
        } catch (Exception exception) {
            throw new InvalidRequestException("人工班次 JSON 格式无效");
        }
        // 解析失败视为「始终开放」太危险；此处至少确保是合法 JSON，班次空则判为不在营业。
        scheduleEvaluator.withinBusinessHours(json, "Asia/Shanghai");
    }

    private SupportBotConfigResponse toConfigResponse(SupportBotConfigEntity config,
                                                      AgentEntity agent,
                                                      AgentResponse detail) {
        boolean keySet = config.getPlatformApiKey() != null && !config.getPlatformApiKey().isBlank();
        return new SupportBotConfigResponse(
                config.getId(),
                config.getSiteId(),
                config.getAgentSn(),
                agent.getId(),
                config.isEnabled(),
                config.getOnlineMode(),
                config.getTimezone(),
                config.getScheduleJson(),
                config.getWelcomeTitle(),
                config.getWelcomeDescription(),
                config.getHomeTitle(),
                config.getBrandName(),
                config.getBrandColor(),
                config.getPlatformBaseUrl() == null ? "" : config.getPlatformBaseUrl(),
                keySet,
                config.getPlatformModelKey() == null ? "" : config.getPlatformModelKey(),
                detail.systemPrompt() == null ? "" : detail.systemPrompt(),
                detail.chatPrologue() == null ? "" : detail.chatPrologue(),
                detail.name(),
                detail.iconUrl() == null ? "" : detail.iconUrl(),
                config.isHumanEnabled(),
                config.getHumanTimezone(),
                config.getHumanScheduleJson(),
                config.getHumanOfflineMessage(),
                config.getHumanBusyMessage(),
                config.getHumanMaxConcurrentDefault(),
                config.isReopenToAiOnClose(),
                config.isQueueEtaEnabled(),
                config.getQuickChipLimit());
    }

    private static String normalizeBaseUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String value = raw.strip();
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        String lower = value.toLowerCase(Locale.ROOT);
        if (!(lower.startsWith("http://") || lower.startsWith("https://"))) {
            throw new InvalidRequestException("请求基地址必须以 http:// 或 https:// 开头");
        }
        return value;
    }

    private SupportFaqItemResponse toFaqItem(SupportFaqEntity faq) {
        return new SupportFaqItemResponse(
                faq.getId(),
                faq.getQuestion(),
                faq.getAnswer(),
                faq.getKeywords() == null ? "" : faq.getKeywords(),
                faq.isEnabled(),
                faq.getSortOrder());
    }

    private static String blankToDefault(String value, String fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        return value.strip();
    }

    private static String firstNonBlank(String primary, String fallback) {
        if (primary != null && !primary.isBlank()) {
            return primary.strip();
        }
        if (fallback != null && !fallback.isBlank()) {
            return fallback.strip();
        }
        return null;
    }
}
