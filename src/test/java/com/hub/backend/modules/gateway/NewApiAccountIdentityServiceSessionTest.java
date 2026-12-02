package com.hub.backend.modules.gateway;

import com.hub.backend.common.config.properties.NewApiProperties;
import com.hub.backend.common.security.SessionPasswordVault;
import com.hub.backend.infra.newapi.NewApiLoginSession;
import com.hub.backend.infra.newapi.NewApiManagementClient;
import com.hub.backend.modules.auth.dto.CurrentUser;
import com.hub.backend.modules.gateway.repository.NewApiAccountRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 用户路径必须走统一的上游会话入口。
 *
 * <p>背景：站点的登录会话有硬上限（{@code AUTH_SESSION_LIMIT}，实测 50）且不会自动回收。
 * 历史上一共有三处各自 {@code login(...)} 且从不登出 —— 目录同步、管理员删号、普通用户建 PAT。
 * 实测把一个测试账号 3 天从 4 个会话涨到 50 个，最后连后台都进不去。</p>
 *
 * <p>现在「缓存 / 换新前回收 / 登录后清遗留 / 失败退避」只在
 * {@link NewApiManagementClient#session} 里写一遍，本类只负责回答
 * "这个用户该用哪个上游账号、密码从哪来"。所以这里的断言就是<b>委托</b>：
 * 一旦有人又在服务层自己 {@code login}，这些用例立刻失败。</p>
 */
class NewApiAccountIdentityServiceSessionTest {

    private NewApiManagementClient newApi;
    private NewApiAccountRepository accounts;
    private SessionPasswordVault passwords;
    private NewApiAccountIdentityService service;

    private static final Long USER_ID = 19L;
    private static final Long SITE_ID = 1L;

    @BeforeEach
    void setUp() {
        newApi = mock(NewApiManagementClient.class);
        accounts = mock(NewApiAccountRepository.class);
        passwords = mock(SessionPasswordVault.class);

        NewApiProperties properties = new NewApiProperties();
        properties.setEnabled(true);

        when(passwords.password(USER_ID)).thenReturn(Optional.of("secret"));
        when(accounts.findByUserId(anyLong())).thenReturn(Optional.empty());

        service = new NewApiAccountIdentityService(newApi, properties, accounts, passwords);
    }

    private CurrentUser user() {
        return new CurrentUser(USER_ID, SITE_ID, "jmumumu");
    }

    private NewApiLoginSession session(String token, long expiresAt) {
        return session(token, expiresAt, "sid-1");
    }

    private NewApiLoginSession session(String token, long expiresAt, String sid) {
        return new NewApiLoginSession(798L, "jmumumu", token, expiresAt, sid);
    }

    @Test
    @DisplayName("登录走统一会话入口，键是 user:<id>")
    void signsInThroughTheUnifiedEntry() {
        long soon = Instant.now().getEpochSecond() + 1800;
        when(newApi.session("user:" + USER_ID, "jmumumu", "secret"))
                .thenReturn(session("pat-1", soon));

        NewApiLoginSession result = service.login(user());

        verify(newApi).session("user:" + USER_ID, "jmumumu", "secret");
        // 服务层不得自己再登录：那会绕开缓存与回收。
        verify(newApi, never()).login(anyString(), anyString());
        assertEquals("pat-1", result.accessToken());
    }

    @Test
    @DisplayName("失效时通过统一入口释放，而不是自己 logout")
    void releasesThroughTheUnifiedEntry() {
        service.forgetSession(USER_ID);

        verify(newApi).releaseSession("user:" + USER_ID);
        verify(newApi, never()).logout(anyString(), anyString());
    }

    /** 显式登出同一个用户不应影响别的用户：键必须带 id。 */
    @Test
    @DisplayName("释放用的是本用户的槽位键")
    void releasesOnlyItsOwnScope() {
        service.forgetSession(USER_ID);

        verify(newApi).releaseSession(eq("user:19"));
        verify(newApi, never()).releaseSession(NewApiManagementClient.SCOPE_CATALOG);
        verify(newApi, never()).releaseSession(NewApiManagementClient.SCOPE_ADMIN);
    }

    /**
     * 注册占名要先拿到 userId 才知道槽位键，所以只能先登录再登记。
     * 登记之后这个账号后续的登录会复用同一条会话，不会多出一条谁也不认的。
     */
    @Test
    @DisplayName("占名校验的会话收编进统一槽位")
    void adoptsTheOneTimeVerificationSession() {
        long soon = Instant.now().getEpochSecond() + 1800;
        when(newApi.login("jmumumu", "candidate")).thenReturn(session("pat-verify", soon));

        service.loginWithCandidate("jmumumu", "candidate");

        verify(newApi).adoptSession(eq("user:798"), any(NewApiLoginSession.class));
    }
}
