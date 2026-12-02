package com.hub.backend.infra.newapi;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hub.backend.common.config.properties.NewApiProperties;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 目录账号的会话不该在后台无限累积。
 *
 * <p>背景：站点的登录会话有硬上限（{@code AUTH_SESSION_LIMIT}，实测 50）且不会自动回收。
 * 进程内只记得「当前这一个」会话的 sid，容器一重启旧会话的 sid 就丢了 —— 于是每重启一次
 * 白占一个槽位，攒满后连登录都被 409 拒掉，只能人工去后台清。</p>
 *
 * <p>这里锁住自愈行为：登录成功后列一次会话，只删「不是当前这个、且 UA 确实是本服务」的旧会话。
 * 运维用浏览器登录同一账号留下的会话必须保留。</p>
 */
class NewApiManagementClientCatalogueSessionTest {

    private static final String KEEP_SID = "sid-current";
    private static final String STALE_1 = "sid-stale-1";
    private static final String STALE_2 = "sid-stale-2";
    private static final String BROWSER_SID = "sid-human";
    /** 另一个副本正在用的会话：同样是本服务的 UA，但刚刚活跃过，不能删。 */
    private static final String PEER_SID = "sid-peer";

    private HttpServer server;
    private NewApiManagementClient client;

    private final AtomicInteger loginCalls = new AtomicInteger();
    private final List<String> revoked = new CopyOnWriteArrayList<>();
    private final List<String> seen = new CopyOnWriteArrayList<>();
    /** 登录响应里的 access_expires_at；0 = 站点没给。 */
    private final AtomicLong loginExpiry = new AtomicLong(0L);

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/user/login", exchange -> {
            // 注意：HttpServer 按前缀匹配，GET /api/user/login/encryption-key 也会落到这里
            // （v2 加密登录要先取公钥）。只有真正的登录 POST 才计数。
            String path = exchange.getRequestURI().getPath();
            seen.add(exchange.getRequestMethod() + " " + path);
            if ("POST".equalsIgnoreCase(exchange.getRequestMethod())
                    && "/api/user/login".equals(path)) {
                loginCalls.incrementAndGet();
            }
            // 登录响应里带 session.sid —— 释放槽位就靠它。
            respond(exchange, 200, """
                    {"success":true,"message":"","data":{
                      "access_token":"tok-abc",
                      "access_expires_at":%d,
                      "session":{"sid":"%s","current":true},
                      "user":{"id":9,"username":"catalogue"}}}
                    """.trim().formatted(loginExpiry.get(), KEEP_SID));
        });
        server.createContext("/api/user/sessions", exchange -> {
            seen.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath());
            respond(exchange, 200, """
                {"success":true,"data":[
                  {"sid":"%s","current":true,"user_agent":"Java-http-client/17.0.20"},
                  {"sid":"%s","current":false,"user_agent":"Java-http-client/17.0.20"},
                  {"sid":"%s","current":false,"user_agent":"Java-http-client/17.0.20"},
                  {"sid":"%s","current":false,"user_agent":"Java-http-client/17.0.20",
                   "last_active_at":%d},
                  {"sid":"%s","current":false,"user_agent":"Mozilla/5.0 (Windows NT 10.0)"}]}
                """.trim().formatted(
                        KEEP_SID, STALE_1, STALE_2, PEER_SID,
                        java.time.Instant.now().getEpochSecond() - 30, BROWSER_SID));
        });

        server.createContext("/api/user/sessions/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            seen.add(exchange.getRequestMethod() + " " + path);
            String sid = path.substring(path.lastIndexOf('/') + 1);
            if ("DELETE".equalsIgnoreCase(exchange.getRequestMethod())) {
                revoked.add(sid);
                respond(exchange, 200,
                        "{\"success\":true,\"data\":{\"revoked_sid\":\"" + sid + "\"}}");
            } else {
                respond(exchange, 405, "{}");
            }
        });
        server.start();

        NewApiProperties properties = new NewApiProperties();
        properties.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        properties.setLoginTimeout(Duration.ofSeconds(5));
        properties.setCatalogTimeout(Duration.ofSeconds(5));
        properties.setCatalogUsername("catalogue");
        properties.setCatalogPassword("secret");
        client = new NewApiManagementClient(properties, new ObjectMapper());
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] payload = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, payload.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(payload);
        }
    }

    @Test
    @DisplayName("登录后清掉上一代进程留下的旧会话，浏览器会话不动")
    void releasesOnlyItsOwnStaleSessions() {
        String token = client.catalogAccessTokenForProvisioning();

        assertEquals("tok-abc", token);
        assertEquals(1, loginCalls.get(), "一次取令牌只该登录一次；实际请求: " + seen);
        assertTrue(revoked.contains(STALE_1), "本服务上一代进程的会话应被释放");
        assertTrue(revoked.contains(STALE_2), "本服务上一代进程的会话应被释放");
        assertFalse(revoked.contains(PEER_SID), "另一个副本刚活跃的会话不能删，否则互踢成登录风暴");
        assertFalse(revoked.contains(BROWSER_SID), "浏览器登录的会话不能被误删");
        assertFalse(revoked.contains(KEEP_SID), "当前正在用的会话不能删");
    }

    @Test
    @DisplayName("同一个进程内再次取令牌复用会话，不再登录、不再清理")
    void reusesTheSessionWithinTheProcess() {
        client.catalogAccessTokenForProvisioning();
        int revokesAfterFirst = revoked.size();

        client.catalogAccessTokenForProvisioning();

        assertEquals(1, loginCalls.get(), "缓存有效期内不该重复登录");
        assertEquals(revokesAfterFirst, revoked.size(), "复用期间不该再动会话列表");
    }
    /**
     * 会话过期 → 换新；换新前必须把旧的按 sid 删掉。
     *
     * <p>只丢掉引用不删，旧会话在站点上依然占着槽位；站点上限 50 且不自动回收，
     * 攒满之后连登录都会被 409 拒掉。</p>
     */
    @Test
    @DisplayName("会话过期后换新，旧会话按 sid 回收")
    void revokesTheExpiredSessionBeforeSigningInAgain() {
        // 第一次登录就返回一个已经过期的时间点：下一次取令牌必然走换新分支。
        loginExpiry.set(java.time.Instant.now().getEpochSecond() - 100);

        client.session("catalog", "catalogue", "secret");
        client.session("catalog", "catalogue", "secret");

        assertEquals(2, loginCalls.get(), "过期后应当重新登录");
        assertTrue(revoked.contains(KEEP_SID), "换新前应删掉旧会话，实际删除 " + revoked);
    }

    /**
     * 登录失败要退避，不能在每个同步周期继续撞。
     *
     * <p>站点对登录发放有频率限制（AUTH_SESSION_ISSUANCE_LIMIT）；失败后不退避只会把日志刷满，
     * 还会把限流窗口越撞越长。</p>
     */
    @Test
    @DisplayName("登录失败后进入退避，不重复撞上游")
    void backsOffAfterAFailedSignIn() {
        // 让登录回 409（会话数满 / 发放限流都走这条）
        server.removeContext("/api/user/login");
        server.createContext("/api/user/login", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if ("POST".equalsIgnoreCase(exchange.getRequestMethod())
                    && "/api/user/login".equals(path)) {
                loginCalls.incrementAndGet();
                respond(exchange, 409, "{\"code\":\"AUTH_SESSION_LIMIT\",\"message\":\"Conflict\"}");
                return;
            }
            respond(exchange, 200, "{\"success\":true}");
        });

        assertThrows(RuntimeException.class,
                () -> client.session("catalog", "catalogue", "secret"));
        int afterFirst = loginCalls.get();

        // 退避窗口内再取：直接抛，不再打上游。
        assertThrows(RuntimeException.class,
                () -> client.session("catalog", "catalogue", "secret"));
        assertEquals(afterFirst, loginCalls.get(), "退避期间不该再登录一次");
    }

    /**
     * 注册占名这类"先登录才知道 userId"的流程，登完要收编进统一槽位，
     * 后续取令牌直接复用，不再多建一条会话。
     */
    @Test
    @DisplayName("收编的会话被后续取令牌复用")
    void reusesTheAdoptedSession() {
        NewApiLoginSession adopted = new NewApiLoginSession(
                9L, "catalogue", "tok-adopted",
                java.time.Instant.now().getEpochSecond() + 1800, "sid-adopted");

        client.adoptSession("user:9", adopted);
        NewApiLoginSession reused = client.session("user:9", "catalogue", "secret");

        assertEquals("tok-adopted", reused.accessToken());
        assertEquals(0, loginCalls.get(), "收编之后不该再登录");
    }
}
