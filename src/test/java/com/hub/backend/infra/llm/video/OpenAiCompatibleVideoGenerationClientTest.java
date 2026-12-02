package com.hub.backend.infra.llm.video;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hub.backend.common.config.properties.LlmProperties;
import com.hub.backend.infra.llm.ProviderCredentials;
import com.hub.backend.infra.llm.dto.UpstreamVideoStatus;
import com.hub.backend.infra.llm.dto.VideoGenerationCommand;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Locks the upstream JSON shape for image / reference inputs.
 *
 * <p>xAI (and the New API xAI plugin) expect {@code image}/{@code reference_images}/{@code last_frame}
 * as {@code {url: "..."}} objects. A bare data-URL string is often ignored, so the job quietly
 * becomes text-to-video — which looks like "参考图没有上传过去".</p>
 */
class OpenAiCompatibleVideoGenerationClientTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private OpenAiCompatibleVideoGenerationClient client;

    @BeforeEach
    void setUp() {
        client = new OpenAiCompatibleVideoGenerationClient(
                HttpClient.newHttpClient(), new LlmProperties(), objectMapper);
    }

    @Test
    void wrapsImageToVideoAsUrlObject() throws Exception {
        String dataUrl = "data:image/png;base64,aaa";
        JsonNode root = objectMapper.readTree(client.requestBody(new VideoGenerationCommand(
                "grok-imagine-video",
                "animate this",
                "image2video",
                "16:9",
                "720p",
                5,
                dataUrl,
                null,
                List.of(),
                null)));

        assertEquals(dataUrl, root.path("image").asText());
        assertEquals(dataUrl, root.path("image_url").asText());
        assertTrue(root.path("reference_images").isMissingNode()
                || root.path("reference_images").isEmpty());
    }

    @Test
    void sendsReferenceImagesAsPlainStringsByDefault() throws Exception {
        String first = "data:image/png;base64,aaa";
        String second = "data:image/jpeg;base64,bbb";
        JsonNode root = objectMapper.readTree(client.requestBody(new VideoGenerationCommand(
                "grok-imagine-video",
                "use <IMAGE_0> and <IMAGE_1>",
                "reference2video",
                "16:9",
                "720p",
                5,
                null,
                null,
                List.of(first, second),
                null)));

        // oai_videos@1.0.0 用 assertHttpUrl() 逐项校验，必须拿到字符串；
        // 发 {"url": ...} 会直接被 400 拦掉，请求根本到不了上游。
        assertEquals(2, root.path("reference_images").size());
        assertTrue(root.path("reference_images").get(0).isTextual(),
                "reference_images 默认必须是字符串数组");
        assertEquals(first, root.path("reference_images").get(0).asText());
        assertEquals(second, root.path("reference_images").get(1).asText());
        assertTrue(root.path("image").isMissingNode() || root.path("image").isNull());
        // 别名 images 不能一起发：New API 的 xAI 插件会把「长度恰为 1 的 images」回填成 image，
        // 单张参考图因此被上游当成首帧。
        assertTrue(root.path("images").isMissingNode() || root.path("images").isEmpty());
    }

    /**
     * 切换到 object 形态后仍然发 {@code {url: ...}} —— 给只认对象的 xAI 系插件用。
     *
     * <p>两种插件的要求相反（字符串 / 对象），所以这个开关必须两边都留得住。</p>
     */
    @Test
    void sendsReferenceImagesAsObjectsWhenConfigured() throws Exception {
        com.hub.backend.common.config.properties.LlmProperties objectShape =
                new com.hub.backend.common.config.properties.LlmProperties();
        objectShape.setVideoReferenceImageShape("object");
        OpenAiCompatibleVideoGenerationClient objectClient =
                new OpenAiCompatibleVideoGenerationClient(
                        java.net.http.HttpClient.newHttpClient(), objectShape, objectMapper);

        String first = "https://cdn.example/a.png";
        JsonNode root = objectMapper.readTree(objectClient.requestBody(new VideoGenerationCommand(
                "grok-imagine-video",
                "animate",
                "reference2video",
                "16:9",
                "720p",
                5,
                null,
                null,
                List.of(first),
                null)));

        assertEquals(first, root.path("reference_images").get(0).path("url").asText());
    }

    /**
     * 单张参考图是最容易被当成首帧的场景：上游同时收到 image 和 reference_images 时按首帧处理，
     * 成片从这张图开始。这里锁住「参考图模式只有一个入参通道」。
     */
    @Test
    void sendsOnlyReferenceImagesWhenASingleReferenceIsUsed() throws Exception {
        String only = "data:image/png;base64,aaa";
        JsonNode root = objectMapper.readTree(client.requestBody(new VideoGenerationCommand(
                "grok-imagine-video",
                "use <IMAGE_0> as the character",
                "reference2video",
                "16:9",
                "720p",
                5,
                null,
                null,
                List.of(only),
                null)));

        assertEquals(1, root.path("reference_images").size());
        assertEquals(only, root.path("reference_images").get(0).asText());
        assertTrue(root.path("image").isMissingNode() || root.path("image").isNull());
        assertTrue(root.path("image_url").isMissingNode() || root.path("image_url").isNull());
        assertTrue(root.path("images").isMissingNode() || root.path("images").isEmpty());
    }

    @Test
    void wrapsLastFrameAsUrlObject() throws Exception {
        String first = "data:image/png;base64,aaa";
        String last = "data:image/png;base64,zzz";
        JsonNode root = objectMapper.readTree(client.requestBody(new VideoGenerationCommand(
                "grok-imagine-video",
                "from first to last",
                "first-last-frame",
                "16:9",
                "720p",
                5,
                first,
                last,
                List.of(),
                null)));

        assertEquals(first, root.path("image").asText());
        assertEquals(last, root.path("last_frame").path("url").asText());
        assertEquals(last, root.path("last_frame_image").asText());
    }

    /**
     * OpenAI 的 Videos 契约里 {@code seconds} 是字符串，New API 的 task 插件按 Go 的 string 直接
     * 反序列化；发数字会被 sora 插件拒成 400（{@code cannot unmarshal number ... of type string}），
     * 而 xAI 插件两种都收。这里锁住「统一发字符串」，避免以后被改回数字。
     */
    @Test
    void sendsSecondsAsAStringForTaskPluginGateways() throws Exception {
        JsonNode root = objectMapper.readTree(client.requestBody(new VideoGenerationCommand(
                "seedance-2.0",
                "a cat surfing",
                "text2video",
                "16:9",
                "720p",
                5,
                null,
                null,
                List.of(),
                null)));

        assertTrue(root.path("seconds").isTextual(), "seconds 必须是字符串");
        assertEquals("5", root.path("seconds").asText());
        // duration 与 seconds 同时出现会被上游 422 拒掉。
        assertTrue(root.path("duration").isMissingNode() || root.path("duration").isNull());
    }

    /**
     * seedance 走 doubao 插件 + Ark 形状：有图时必须用 content[] 才能带 role（参考图 vs 首帧）。
     * 插件对带 content 的请求体原样透传，所以这几项要按 Ark 的字面名字发。
     */
    @Test
    void sendsReferenceImagesForBothXaiAndArkInOnePayload() throws Exception {
        String first = "data:image/png;base64,aaa";
        String second = "data:image/jpeg;base64,bbb";
        JsonNode root = objectMapper.readTree(client.requestBody(new VideoGenerationCommand(
                "seedance2.0 mini Love",
                "use the person in the picture",
                "reference2video",
                "9:16",
                "720p",
                5,
                null,
                null,
                List.of(first, second),
                null)));

        JsonNode content = root.path("content");
        assertEquals(3, content.size());
        assertEquals("text", content.get(0).path("type").asText());
        assertEquals("use the person in the picture", content.get(0).path("text").asText());
        assertEquals("image_url", content.get(1).path("type").asText());
        assertEquals("reference_image", content.get(1).path("role").asText());
        assertEquals(first, content.get(1).path("image_url").path("url").asText());
        assertEquals("reference_image", content.get(2).path("role").asText());
        assertEquals(second, content.get(2).path("image_url").path("url").asText());
        // xAI 同时看到 duration 与 seconds 会 422，所以只发字符串 seconds。
        assertEquals("5", root.path("seconds").asText());
        assertTrue(root.path("duration").isMissingNode() || root.path("duration").isNull());
        assertEquals("720p", root.path("resolution").asText());
        assertEquals("9:16", root.path("ratio").asText());
        // 同一份载荷同时给 xAI 和 Ark 读：xAI 认 reference_images，Ark 认 content 的 role。
        assertEquals(2, root.path("reference_images").size());
        assertEquals("reference_image", content.get(1).path("role").asText());
        // 参考模式下不能出现首帧字段，否则 xAI 会把参考图当开场画面。
        assertTrue(root.path("image").isMissingNode() || root.path("image").isNull());
        // input_reference 语义是「从哪一帧开始」，xAI 插件会把它提升成 image。默认名单为空，
        // 所以参考图绝不能借它上路。
        assertTrue(root.path("input_reference").isMissingNode()
                        || root.path("input_reference").isNull(),
                "参考图模式默认不能带 input_reference，否则会退化成首帧");
        // image_urls 默认不发：这个端点会对它直接 400 "image_urls is not supported"，
        // 连 reference_images 都读不到。参考图已由 reference_images + content[role] 表达。
        assertTrue(root.path("image_urls").isMissingNode() || root.path("image_urls").isEmpty(),
                "默认不应发送 image_urls");
    }

    /**
     * 只有名单里声明过的模型才补 input_reference —— 这类模型所在通道的插件只认这个字段，
     * 参考图送不进去就静默降级成文生视频，只能接受「首帧」这层语义。
     */
    @Test
    void addsInputReferenceOnlyForModelsWhoseChannelKeepsNothingElse() throws Exception {
        LlmProperties properties = new LlmProperties();
        properties.setVideoInputReferenceModels(List.of("seedance-2.0", " sora-2 "));
        OpenAiCompatibleVideoGenerationClient listed = new OpenAiCompatibleVideoGenerationClient(
                HttpClient.newHttpClient(), properties, objectMapper);

        String first = "data:image/png;base64,aaa";
        String second = "data:image/jpeg;base64,bbb";
        JsonNode listedRoot = objectMapper.readTree(listed.requestBody(new VideoGenerationCommand(
                "Seedance-2.0",
                "use the person in the picture",
                "reference2video",
                "9:16",
                "720p",
                5,
                null,
                null,
                List.of(first, second),
                null)));
        assertEquals(first, listedRoot.path("input_reference").asText());
        // 参考图本体照旧发，插件丢掉也由它自己决定。
        assertEquals(2, listedRoot.path("reference_images").size());

        JsonNode otherRoot = objectMapper.readTree(listed.requestBody(new VideoGenerationCommand(
                "grok-imagine-video-1.5",
                "use the person in the picture",
                "reference2video",
                "9:16",
                "720p",
                5,
                null,
                null,
                List.of(first, second),
                null)));
        assertTrue(otherRoot.path("input_reference").isMissingNode()
                        || otherRoot.path("input_reference").isNull(),
                "名单外的模型（xAI 通道）不能被补 input_reference");
    }

    @Test
    void sendsFirstFrameForBothXaiAndArkInOnePayload() throws Exception {
        String dataUrl = "data:image/png;base64,aaa";
        JsonNode root = objectMapper.readTree(client.requestBody(new VideoGenerationCommand(
                "seedance-2.0",
                "animate this",
                "image2video",
                "16:9",
                "720p",
                5,
                dataUrl,
                null,
                List.of(),
                null)));

        JsonNode content = root.path("content");
        assertEquals(2, content.size());
        assertEquals("first_frame", content.get(1).path("role").asText());
        assertEquals(dataUrl, content.get(1).path("image_url").path("url").asText());
    }

    /**
     * OpenAI Videos 的查询结果只有状态、没有 URL（{@code {"id":"task_...","status":"completed"}}），
     * 成品放在 {@code /v1/videos/{id}/content}。以前这里直接判失败，已出片、已计费的任务被标成
     * 「succeeded without a result URL」，前端就一直转圈。
     */
    @Test
    void resolvesTheContentRouteWhenTheStatusPayloadCarriesNoUrl() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/videos/task_probe", exchange -> {
            byte[] payload = ("{\"id\":\"task_probe\",\"object\":\"video\",\"model\":\"seedance-2.0\","
                    + "\"status\":\"completed\",\"progress\":100}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, payload.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(payload);
            }
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            LlmProperties properties = new LlmProperties();
            properties.setBaseUrl(baseUrl);
            properties.setVideosPath("/videos");
            properties.setVideoStatusPath("/v1/videos");
            OpenAiCompatibleVideoGenerationClient polling = new OpenAiCompatibleVideoGenerationClient(
                    HttpClient.newHttpClient(), properties, objectMapper);

            UpstreamVideoStatus status = polling.poll(
                    new ProviderCredentials("OPENAI_COMPATIBLE", baseUrl, "sk-test",
                            null, null, null, "/videos", "/v1/videos", null, null),
                    "task_probe");

            assertEquals(UpstreamVideoStatus.State.SUCCEEDED, status.state());
            assertEquals(baseUrl + "/videos/task_probe/content", status.videoUrl());
        } finally {
            server.stop(0);
        }
    }

    /**
     * 只是主路径路由用错时，备用路径还能查到 —— 绝不能判成「任务不存在」。
     *
     * <p>这是 {@code task_not_found} 修复必须守住的边界：{@code /xai/v1/videos/{id}} 是给
     * 插件任务准备的，OpenAI 形状的任务在它下面查不到。如果看到 404 就判终态，会把一个
     * 正在跑、已经付费的任务杀掉。</p>
     */
    @Test
    void stillRecoversWhenOnlyThePrimaryStatusPathIsWrong() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/xai/v1/videos/task_live", exchange -> {
            byte[] payload = "{\"error\":{\"code\":\"task_not_found\"}}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(404, payload.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(payload);
            }
        });
        server.createContext("/videos/task_live", exchange -> {
            byte[] payload = ("{\"id\":\"task_live\",\"status\":\"running\",\"progress\":40}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, payload.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(payload);
            }
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            LlmProperties properties = new LlmProperties();
            properties.setBaseUrl(baseUrl);
            properties.setVideosPath("/videos");
            properties.setVideoStatusPath("/xai/v1/videos");
            OpenAiCompatibleVideoGenerationClient polling = new OpenAiCompatibleVideoGenerationClient(
                    HttpClient.newHttpClient(), properties, objectMapper);

            UpstreamVideoStatus status = polling.poll(
                    new ProviderCredentials("OPENAI_COMPATIBLE", baseUrl, "sk-test",
                            null, null, null, "/videos", "/xai/v1/videos", null, null),
                    "task_live");

            assertEquals(UpstreamVideoStatus.State.RUNNING, status.state());
            assertEquals(40, status.progress());
        } finally {
            server.stop(0);
        }
    }

    /**
     * 两条状态路径都 404：任务在上游确实不存在，必须作为终态上报。
     *
     * <p>实测踩过：一个任务提交后每 5 秒回 404 task_not_found，被轮询了 298 次、烧到 25 分钟
     * 超时才判失败。这条断言把「404 是终态」这个语义固定下来，否则调用方只能当成临时故障
     * 无脑重试。</p>
     */
    @Test
    void marksTheTaskAsGoneWhenBothStatusPathsReturn404() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // /xai/v1/videos/... 与 /v1/videos/... 两条路径都回同一个 404。
        var notFound = (com.sun.net.httpserver.HttpHandler) exchange -> {
            byte[] payload = ("{\"error\":{\"code\":\"task_not_found\","
                    + "\"message\":\"Task not found\"}}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(404, payload.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(payload);
            }
        };
        // 主路径由 videoStatusPath=/xai/v1/videos 拼出；备用路径是 baseUrl+videosPath
        // （这里 baseUrl 没有 /v1，所以备用是 /videos/{id}）。
        server.createContext("/xai/v1/videos/task_gone", notFound);
        server.createContext("/videos/task_gone", notFound);
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            LlmProperties properties = new LlmProperties();
            properties.setBaseUrl(baseUrl);
            properties.setVideosPath("/videos");
            properties.setVideoStatusPath("/xai/v1/videos");
            OpenAiCompatibleVideoGenerationClient polling = new OpenAiCompatibleVideoGenerationClient(
                    HttpClient.newHttpClient(), properties, objectMapper);

            var failure = org.junit.jupiter.api.Assertions.assertThrows(
                    com.hub.backend.common.exception.LlmInvocationException.class,
                    () -> polling.poll(
                            new ProviderCredentials("OPENAI_COMPATIBLE", baseUrl, "sk-test",
                                    null, null, null, "/videos", "/xai/v1/videos", null, null),
                            "task_gone"));

            assertEquals(Integer.valueOf(404), failure.getUpstreamStatus());
            assertEquals("task_not_found", failure.getUpstreamCode());
        } finally {
            server.stop(0);
        }
    }

    /**
     * 配置了素材上传地址后，data URL 必须先换成公网链接：多数供应商只认 https 图片，
     * 内联 base64 会被静默忽略，任务退化成文生视频。
     */
    @Test
    void uploadsInlineReferenceWhenAssetHostIsConfigured() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/uploads", exchange -> {
            byte[] body = "{\"id\":\"f1\",\"url\":\"https://cdn.example/ref.png\"}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        try {
            LlmProperties properties = new LlmProperties();
            properties.setVideoUploadUrl(
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/uploads");
            properties.setVideoUploadApiKey("sk-up");
            OpenAiCompatibleVideoGenerationClient uploading =
                    new OpenAiCompatibleVideoGenerationClient(HttpClient.newHttpClient(), properties,
                            objectMapper);

            JsonNode root = objectMapper.readTree(uploading.requestBody(new VideoGenerationCommand(
                    "seedance2.0 mini Love",
                    "use the person in the picture",
                    "reference2video",
                    "9:16",
                    "720p",
                    5,
                    null,
                    null,
                    List.of("data:image/png;base64,YWFh"),
                    null)));

            String uploaded = "https://cdn.example/ref.png";
            assertEquals(uploaded, root.path("reference_images").get(0).asText());
            assertTrue(root.path("image_urls").isMissingNode()
                            || root.path("image_urls").isEmpty(),
                    "默认不应发送 image_urls（该端点会 400 拒绝）");
            assertEquals(uploaded, root.path("content").get(1).path("image_url").path("url").asText());
            // 换成公网链接后依然不能落到 input_reference：那会让视频从参考图开始播。
            assertTrue(root.path("input_reference").isMissingNode()
                    || root.path("input_reference").isNull());
        } finally {
            server.stop(0);
        }
    }
    /**
     * 经中继转发时，状态接口回的是**供应商 uuid**，而中继的 content 路由只认它自己的 task id。
     *
     * <p>实测症状：视频生成成功、额度也扣了，但取件 404「Task not found」——
     * 用户看到的是「生成完却拿不到文件」。这里把「用我们提交时拿到的 id 替换」固定下来，
     * 这样取件可以走内网中继地址，不必再配供应商 origin 与额外密钥。</p>
     */
    @Test
    void fetchesFromTheRelayUsingTheTaskIdWeSubmitted() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // 上游状态：成功，但 URL 里是供应商自己的 uuid。
        server.createContext("/xai/v1/videos/task_ours", exchange -> {
            byte[] payload = ("{\"status\":\"succeeded\",\"progress\":100,"
                    + "\"video\":{\"url\":\"/v1/videos/upstream-uuid-abc/content\"}}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, payload.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(payload);
            }
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            LlmProperties properties = new LlmProperties();
            properties.setBaseUrl(baseUrl);
            properties.setVideosPath("/videos");
            properties.setVideoStatusPath("/xai/v1/videos");
            OpenAiCompatibleVideoGenerationClient polling = new OpenAiCompatibleVideoGenerationClient(
                    HttpClient.newHttpClient(), properties, objectMapper);

            UpstreamVideoStatus status = polling.poll(credentials(baseUrl + "/v1"), "task_ours");

            assertTrue(status.videoUrl().endsWith("/v1/videos/task_ours/content"),
                    "应按我们提交的 task id 取件，实际是 " + status.videoUrl());
            assertTrue(!status.videoUrl().contains("upstream-uuid-abc"),
                    "不能沿用上游回的那个 uuid，中继不认");
        } finally {
            server.stop(0);
        }
    }

    private static ProviderCredentials credentials(String baseUrl) {
        return new ProviderCredentials(
                "OPENAI_COMPATIBLE", baseUrl, "sk-test", null, null, null);
    }
    /**
     * 参考图必须是「上游拉得到的公网链接」，不能是内联 data URL。
     *
     * <p>上游插件用 {@code assertHttpUrl} 逐项校验，data URL 不会报错而是**被静默忽略** ——
     * 任务于是退化成纯文生视频。实测过一次：前台明明传了参考图，任务详情的 api_prompt 却是
     * 「全新文生视频创作（纯文本全新生成，严禁参考任何历史图片或上下文）」。</p>
     *
     * <p>这一条锁住：配了 public-base-url 时，参考图落 public-root 并换成 media 链接。</p>
     */
    @Test
    void publishesReferenceImagesAsPublicLinksWhenABaseUrlIsConfigured() throws Exception {
        java.nio.file.Path publicRoot = java.nio.file.Files.createTempDirectory("video-refs");
        try {
            LlmProperties properties = new LlmProperties();
            properties.setPublicBaseUrl("https://hub.example");
            properties.setBaseUrl("https://relay.example/v1");
            com.hub.backend.common.config.properties.StorageProperties storage =
                    new com.hub.backend.common.config.properties.StorageProperties();
            storage.setPublicRoot(publicRoot.toString());

            OpenAiCompatibleVideoGenerationClient publishing =
                    new OpenAiCompatibleVideoGenerationClient(
                            HttpClient.newHttpClient(), properties, objectMapper,
                            new com.hub.backend.infra.llm.PublicMediaPublisher(storage, properties));

            String dataUrl = "data:image/png;base64,"
                    + java.util.Base64.getEncoder().encodeToString(new byte[]{1, 2, 3, 4});
            String url = publishing.publicMediaUrl(dataUrl);

            assertTrue(url.startsWith("https://hub.example/media/video-references/"),
                    "参考图应换成公网链接，实际是 " + url);
            assertTrue(!url.startsWith("data:"), "不能把 data URL 直接交给上游");

            // 文件真的落盘了，且落在专用子目录（不和图片编辑的混在一起）。
            String fileName = url.substring(url.lastIndexOf('/') + 1);
            assertTrue(java.nio.file.Files.exists(
                            publicRoot.resolve("video-references").resolve(fileName)),
                    "参考图应写到 public-root/video-references/");
        } finally {
            try (var walk = java.nio.file.Files.walk(publicRoot)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                    try {
                        java.nio.file.Files.deleteIfExists(path);
                    } catch (java.io.IOException ignored) {
                        // 清理失败不影响断言结果
                    }
                });
            }
        }
    }

    /** 既没配上传端点也没配公网基地址时，退回 data URL（现状），不能抛异常。 */
    @Test
    void keepsTheDataUrlWhenNothingIsConfigured() {
        String dataUrl = "data:image/png;base64,AAAA";
        assertEquals(dataUrl, client.publicMediaUrl(dataUrl));
    }
    /**
     * muse 系任务回的是绝对媒体路径 {@code /v1/media/<hash>.mp4}，
     * 必须按供应商的下载源解析，不能拼到中继上。
     *
     * <p>实测（2026-11-14，api.demo-relay.online）：</p>
     * <ul>
     *   <li>中继 {@code GET /v1/videos/{task}/content} → 502 artifact_request_rejected；</li>
     *   <li>中继 {@code /v1/media/<hash>.mp4} → 404（不代理媒体）；</li>
     *   <li>供应商 {@code http://38.246.114.88:18610/v1/media/<hash>.mp4} → 200 video/mp4，
     *       字节数与任务记录的 result.bytes 完全一致。</li>
     * </ul>
     *
     * <p>所以这类模型靠 {@code video_download_base_url} 就能取回来，不需要中继的 artifact 代理。</p>
     */
    @Test
    void resolvesMediaPathsAgainstTheDeclaredDownloadOrigin() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/xai/v1/videos/task_media", exchange -> {
            byte[] payload = ("{\"status\":\"completed\",\"progress\":100,"
                    + "\"video\":{\"url\":\"/v1/media/abc123.mp4\"},"
                    + "\"result\":{\"bytes\":42,\"url\":\"/v1/media/abc123.mp4\"}}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, payload.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(payload);
            }
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            LlmProperties properties = new LlmProperties();
            properties.setBaseUrl(baseUrl);
            properties.setVideosPath("/videos");
            properties.setVideoStatusPath("/xai/v1/videos");
            OpenAiCompatibleVideoGenerationClient polling = new OpenAiCompatibleVideoGenerationClient(
                    HttpClient.newHttpClient(), properties, objectMapper);

            // 供应商的媒体宿主，与提交用的中继地址不是同一个。
            ProviderCredentials supplier = new ProviderCredentials(
                    "OPENAI_COMPATIBLE", baseUrl + "/v1", "sk-test", null, null, null,
                    null, null, "http://38.246.114.88:18610", null);

            UpstreamVideoStatus status = polling.poll(supplier, "task_media");

            assertEquals("http://38.246.114.88:18610/v1/media/abc123.mp4", status.videoUrl(),
                    "媒体路径应按声明的下载源解析，不能拼到中继");
        } finally {
            server.stop(0);
        }
    }
}
