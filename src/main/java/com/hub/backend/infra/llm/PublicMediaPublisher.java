package com.hub.backend.infra.llm;

import com.hub.backend.common.config.properties.LlmProperties;
import com.hub.backend.common.config.properties.StorageProperties;
import com.hub.backend.common.exception.LlmInvocationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Locale;
import java.util.UUID;

/**
 * 把图片编辑的参考图落成「上游拉得到的链接」。
 *
 * <p>这个网关的 {@code /images/edits} 只收 JSON，参考图必须是一个 URL。所以图生图的第一步不再是
 * 拼 multipart，而是把字节写进 {@code app.storage.public-root} —— 那个目录由
 * {@code MediaResourceConfig} 挂在 {@code /media/**} 下、匿名可读，正好满足上游拉图的需要。</p>
 *
 * <p><b>为什么不用 local-root。</b>那是用户附件目录，只经带鉴权的接口暴露（{@code /api/v1/files/{id}/content}），
 * 上游拉不到；就算拉得到，也等于把私有附件变成「知道 URL 就能下载」。</p>
 *
 * <p><b>为什么不直接发 data URI。</b>OpenAI 契约里 {@code image} 也接受 base64，但这个网关的
 * JSON 路由不接受超长内联体（图片动辄几 MB），而且日志里会出现整段 base64。落成链接最稳。</p>
 */
@Component
public class PublicMediaPublisher {

    private static final Logger log =
            LoggerFactory.getLogger(PublicMediaPublisher.class);

    /** 图片编辑参考图的子目录，避免和工具图标、案例图混在一起。 */
    private static final String EDIT_SUBDIRECTORY = "edit-references";

    /** 视频参考图 / 首尾帧的子目录。 */
    public static final String VIDEO_SUBDIRECTORY = "video-references";

    /** 对外暴露的路径前缀，与 {@code MediaResourceConfig} 保持一致。 */
    private static final String MEDIA_PREFIX = "/media";

    private final StorageProperties storage;
    private final LlmProperties llm;

    public PublicMediaPublisher(StorageProperties storage, LlmProperties llm) {
        this.storage = storage;
        this.llm = llm;
    }

    /**
     * 把参考图变成上游能读的形态：配了外部地址就给链接，否则退回 data URI。
     *
     * <p>两种都被实测接受。优先链接是因为日志和请求体都干净（几 MB 的 base64 会让
     * 报文膨胀、排查时也没法看）；但链接要求本服务对外可达 —— 只在内网、或端口没映射出去时
     * 上游根本拉不到。这时 data URI 是唯一可行的形态，比直接失败好。</p>
     *
     * <p>早期版本在缺 {@code public-base-url} 时直接抛异常，等于把「没配一个可选地址」
     * 变成「图生图完全没有」。改用 data URI 之后这个配置项就真的只是优化项了。</p>
     */
    public String resolve(byte[] bytes, String mimeType) {
        return resolve(bytes, mimeType, EDIT_SUBDIRECTORY);
    }

    /**
     * 同 {@link #resolve(byte[], String)}，但可以指定落到 public-root 下的哪个子目录。
     *
     * <p>视频的参考图和图片编辑的参考图分开存，排查时一眼能看出是谁的；
     * 清理策略也可以各自独立。</p>
     */
    public String resolve(byte[] bytes, String mimeType, String subdirectory) {
        String base = llm.getPublicBaseUrl();
        if (base == null || base.isBlank()) {
            return toDataUri(bytes, mimeType);
        }
        return publish(bytes, mimeType, subdirectory);
    }

    /** 把字节包成 {@code data:<mime>;base64,...}。 */
    String toDataUri(byte[] bytes, String mimeType) {
        if (bytes == null || bytes.length == 0) {
            throw new LlmInvocationException("Image editing reference is empty");
        }
        String type = mimeType == null || mimeType.isBlank() ? "image/png" : mimeType.strip();
        return "data:" + type + ";base64,"
                + java.util.Base64.getEncoder().encodeToString(bytes);
    }

    /**
     * 写盘并返回上游可拉取的绝对 URL。
     *
     * @param bytes    图片字节
     * @param mimeType MIME 类型，用于挑扩展名；未知时退化为 {@code .png}
     * @return 例如 {@code http://localhost:8080/media/edit-references/<uuid>.png}
     * @throws LlmInvocationException 没配外部地址，或写盘失败
     */
    public String publish(byte[] bytes, String mimeType) {
        return publish(bytes, mimeType, EDIT_SUBDIRECTORY);
    }

    /**
     * 写盘并返回上游可拉取的绝对 URL。
     *
     * @param subdirectory public-root 下的子目录，例如 {@code video-references}
     */
    public String publish(byte[] bytes, String mimeType, String subdirectory) {
        String base = llm.getPublicBaseUrl();
        if (base == null || base.isBlank()) {
            throw new LlmInvocationException(
                    "Image editing needs LLM_PUBLIC_BASE_URL so the gateway can fetch the "
                            + "reference image; set it to this service's externally reachable origin");
        }
        if (bytes == null || bytes.length == 0) {
            throw new LlmInvocationException("Image editing reference is empty");
        }

        String extension = extensionOf(mimeType);
        String fileName = UUID.randomUUID() + extension;
        Path directory = Path.of(storage.getPublicRoot())
                .toAbsolutePath()
                .normalize()
                .resolve(subdirectory);
        try {
            Files.createDirectories(directory);
            Path target = directory.resolve(fileName);
            // CREATE_NEW：UUID 撞名的概率可以忽略，但真撞上时宁可失败也不要覆盖别人的文件。
            Files.write(target, bytes, StandardOpenOption.CREATE_NEW);
        } catch (IOException exception) {
            throw new LlmInvocationException(
                    "Unable to store the media reference: " + exception.getMessage(),
                    exception);
        }

        String origin = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        String url = origin + MEDIA_PREFIX + "/" + subdirectory + "/" + fileName;
        log.debug("Published media reference to {}", url);
        return url;
    }

    /** 从 MIME 猜扩展名；不知道就 png——大多数编辑模型都收。 */
    private static String extensionOf(String mimeType) {
        if (mimeType == null || mimeType.isBlank()) {
            return ".png";
        }
        String normalized = mimeType.strip().toLowerCase(Locale.ROOT);
        int slash = normalized.indexOf('/');
        String subtype = slash >= 0 ? normalized.substring(slash + 1) : normalized;
        // image/jpeg 的扩展名不是 .jpeg 的习惯写法，统一成 .jpg
        if ("jpeg".equals(subtype)) {
            return ".jpg";
        }
        if (subtype.matches("[a-z0-9]{1,5}")) {
            return "." + subtype;
        }
        return ".png";
    }
}
