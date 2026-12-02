package com.hub.backend.modules.chat;

import com.hub.backend.infra.llm.dto.LlmImageAttachment;
import com.hub.backend.modules.agent.ChatAttachmentLoader;
import com.hub.backend.modules.auth.dto.CurrentUser;
import com.hub.backend.modules.file.entity.FileAssetType;
import com.hub.backend.modules.file.entity.UploadedFileEntity;
import com.hub.backend.modules.file.repository.UploadedFileRepository;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * Resolves focus / recent images for chat {@code edit_image} and vision continuity.
 *
 * <ol>
 *   <li>Explicit focus file ids（兼容旧客户端；对话页 GPT 式改图不传）</li>
 *   <li>Otherwise the newest {@code generated} / {@code edit_result} image</li>
 *   <li>Otherwise the newest user upload ({@code chat_attachment} / {@code reference})</li>
 * </ol>
 *
 * <p>本轮刚上传、且无显式 focus 时，由 {@link com.hub.backend.modules.agent.tool.ToolContext#images}
 * 承接，不经过本解析器。</p>
 */
@Component
public class ChatImageFocusResolver {

    private static final int SCAN_PAGE = 24;
    public static final int MAX_FOCUS_IMAGES = 4;
    public static final int DEFAULT_VISION_RECENT = 2;

    private final UploadedFileRepository files;
    private final ChatAttachmentLoader attachmentLoader;

    public ChatImageFocusResolver(UploadedFileRepository files, ChatAttachmentLoader attachmentLoader) {
        this.files = files;
        this.attachmentLoader = attachmentLoader;
    }

    public List<LlmImageAttachment> resolve(CurrentUser currentUser,
                                            Long conversationId,
                                            Long focusFileId) {
        List<Long> ids = focusFileId != null && focusFileId > 0 ? List.of(focusFileId) : List.of();
        return resolve(currentUser, conversationId, ids);
    }

    public List<LlmImageAttachment> resolve(CurrentUser currentUser,
                                            Long conversationId,
                                            List<Long> focusFileIds) {
        List<Long> explicit = normalizeIds(focusFileIds);
        if (!explicit.isEmpty()) {
            return attachmentLoader.loadForNewMessage(currentUser, explicit).images();
        }
        if (conversationId == null) {
            return List.of();
        }
        Long latestId = latestEditableFileId(currentUser.userId(), conversationId);
        if (latestId == null) {
            return List.of();
        }
        return attachmentLoader.loadForNewMessage(currentUser, List.of(latestId)).images();
    }

    /**
     * 无本轮上传时，把会话近图塞进多模态，便于「上一张图」类分析而不必重传。
     */
    public List<LlmImageAttachment> resolveRecentForVision(CurrentUser currentUser,
                                                           Long conversationId,
                                                           int limit) {
        if (conversationId == null || limit <= 0) {
            return List.of();
        }
        List<Long> ids = latestEditableFileIds(
                currentUser.userId(), conversationId, Math.min(limit, MAX_FOCUS_IMAGES));
        if (ids.isEmpty()) {
            return List.of();
        }
        return attachmentLoader.loadForNewMessage(currentUser, ids).images();
    }

    /** 会话里是否已有可继续改 / 可再分析的图。 */
    public boolean conversationHasEditableImage(Long userId, Long conversationId) {
        return latestEditableFileId(userId, conversationId) != null;
    }

    /** @deprecated 用 {@link #conversationHasEditableImage} */
    @Deprecated
    public boolean conversationHasGeneratedImage(Long userId, Long conversationId) {
        return conversationHasEditableImage(userId, conversationId);
    }

    Long latestEditableFileId(Long userId, Long conversationId) {
        List<Long> ids = latestEditableFileIds(userId, conversationId, 1);
        return ids.isEmpty() ? null : ids.get(0);
    }

    /**
     * 优先最新生成/改图结果；若没有，再取最新上传图。
     * 多张时按 id 降序（更新的在前）。
     */
    List<Long> latestEditableFileIds(Long userId, Long conversationId, int limit) {
        if (limit <= 0) {
            return List.of();
        }
        var page = files.findByUserIdAndConversationIdAndStatusOrderByIdDesc(
                userId, conversationId, UploadedFileEntity.STATUS_UPLOADED,
                PageRequest.of(0, SCAN_PAGE));
        List<Long> generated = new ArrayList<>();
        List<Long> uploads = new ArrayList<>();
        for (UploadedFileEntity row : page.getContent()) {
            if (!isImageMime(row.getMimeType())) {
                continue;
            }
            FileAssetType type = row.getAssetType();
            if (type == FileAssetType.GENERATED || type == FileAssetType.EDIT_RESULT) {
                if (generated.size() < limit) {
                    generated.add(row.getId());
                }
            } else if (type == FileAssetType.CHAT_ATTACHMENT || type == FileAssetType.REFERENCE) {
                if (uploads.size() < limit) {
                    uploads.add(row.getId());
                }
            }
            if (generated.size() >= limit) {
                break;
            }
        }
        if (!generated.isEmpty()) {
            return List.copyOf(generated);
        }
        return uploads.size() > limit ? List.copyOf(uploads.subList(0, limit)) : List.copyOf(uploads);
    }

    /** @deprecated 用 {@link #latestEditableFileId} */
    @Deprecated
    Long latestGeneratedFileId(Long userId, Long conversationId) {
        return latestEditableFileId(userId, conversationId);
    }

    static List<Long> normalizeIds(List<Long> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<Long> unique = new LinkedHashSet<>();
        for (Long id : raw) {
            if (id != null && id > 0) {
                unique.add(id);
            }
            if (unique.size() >= MAX_FOCUS_IMAGES) {
                break;
            }
        }
        return List.copyOf(unique);
    }

    private static boolean isImageMime(String mime) {
        return mime != null && mime.toLowerCase().startsWith("image/");
    }
}
