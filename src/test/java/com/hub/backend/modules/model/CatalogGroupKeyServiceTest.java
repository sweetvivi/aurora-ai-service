package com.hub.backend.modules.model;

import com.hub.backend.common.config.properties.NewApiProperties;
import com.hub.backend.infra.newapi.NewApiLoginSession;
import com.hub.backend.infra.newapi.NewApiManagementClient;
import com.hub.backend.infra.newapi.NewApiModelPlaza;
import com.hub.backend.modules.gateway.crypto.AesGcmTokenCipher;
import com.hub.backend.modules.model.entity.NewApiCatalogGroupKeyEntity;
import com.hub.backend.modules.model.repository.NewApiCatalogGroupKeyRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 目录同步的「分组 key 实测」部分：key 复用、缺失时新建、失败只影响该分组。
 */
class CatalogGroupKeyServiceTest {

    private NewApiManagementClient newApi;
    private NewApiCatalogGroupKeyRepository keys;
    private CatalogGroupKeyService service;

    @BeforeEach
    void setUp() {
        newApi = mock(NewApiManagementClient.class);
        keys = mock(NewApiCatalogGroupKeyRepository.class);

        NewApiProperties properties = new NewApiProperties();
        properties.setEnabled(true);
        properties.setBaseUrl("https://new-api.example");
        properties.setCatalogUsername("catalog-bot");
        properties.setCatalogPassword("secret");
        // 32 字节的 base64 密钥；真实部署由 NEW_API_ENCRYPTION_KEY 提供。
        properties.setEncryptionKey(
                Base64.getEncoder().encodeToString(new byte[32]));

        service = new CatalogGroupKeyService(
                newApi, properties, keys, new AesGcmTokenCipher(properties));
    }

    @Test
    void reusesAStoredKeyInsteadOfCreatingAnotherOne() {
        NewApiCatalogGroupKeyEntity stored = activeKeyFor("图片生成", "sk-stored");
        when(keys.findByGroupKey("图片生成")).thenReturn(java.util.Optional.of(stored));

        Map<String, String> result = service.keysByGroup(List.of("图片生成"));

        assertEquals(Map.of("图片生成", "sk-stored"), result);
        // 复用时连登录都不该发生：登录会占上游的会话额度。
        verify(newApi, never()).catalogAccessTokenForProvisioning();
        verify(newApi, never()).createRelayTokenReturningId(anyString(), anyString(), anyString());
    }

    @Test
    void createsAKeyForAGroupItHasNeverSeen() {
        when(keys.findByGroupKey("视频分组")).thenReturn(java.util.Optional.empty());
        when(newApi.catalogAccessTokenForProvisioning()).thenReturn("login-token");
        when(newApi.createRelayTokenReturningId(anyString(), anyString(), anyString()))
                .thenReturn(42L);
        when(newApi.revealToken(anyString(), anyLong())).thenReturn("sk-new");

        Map<String, String> result = service.keysByGroup(List.of("视频分组"));

        assertEquals(Map.of("视频分组", "sk-new"), result);
        verify(keys).save(any(NewApiCatalogGroupKeyEntity.class));
    }

    @Test
    void oneBrokenGroupDoesNotStopTheOthers() {
        when(keys.findByGroupKey("坏分组")).thenReturn(java.util.Optional.empty());
        when(keys.findByGroupKey("好分组"))
                .thenReturn(java.util.Optional.of(activeKeyFor("好分组", "sk-good")));
        when(newApi.catalogAccessTokenForProvisioning()).thenReturn("login-token");
        when(newApi.createRelayTokenReturningId(anyString(), anyString(), anyString()))
                .thenThrow(new IllegalStateException("quota exceeded"));

        Map<String, String> result = service.keysByGroup(List.of("坏分组", "好分组"));

        // 坏分组被跳过（并记下失败原因），好分组照常可用。
        assertEquals(Map.of("好分组", "sk-good"), result);
        verify(keys).save(any(NewApiCatalogGroupKeyEntity.class));
    }

    @Test
    void anEntityWithoutUsableCiphertextIsTreatedAsMissing() {
        NewApiCatalogGroupKeyEntity broken = new NewApiCatalogGroupKeyEntity("default", "n");
        broken.markActive(1L, null, null, null);
        when(keys.findByGroupKey("default")).thenReturn(java.util.Optional.of(broken));

        assertTrue(service.existingKey("default").isEmpty());
    }

    @Test
    void isConfiguredRequiresBothCredentials() {
        assertTrue(service.isConfigured());

        NewApiProperties half = new NewApiProperties();
        half.setEnabled(true);
        half.setBaseUrl("https://new-api.example");
        half.setCatalogUsername("catalog-bot");
        CatalogGroupKeyService withoutPassword = new CatalogGroupKeyService(
                newApi, half, keys, new AesGcmTokenCipher(half));
        assertFalse(withoutPassword.isConfigured());
        assertEquals(Map.of(), withoutPassword.keysByGroup(List.of("default")));
    }

    /**
     * 重建时若登录都不可用，必须**原样保留**旧 key 的密文。
     *
     * <p>实测事故：早期实现先作废（清空密文）再尝试重建，登录一失败（凭据错/账号被封/签发
     * 限流），重建必然失败，而旧 key 已经被清掉了 —— 一次运行毁掉 33 个分组的 key，
     * 目录当场瘫掉，且不可恢复。</p>
     */
    @Test
    void keepsTheStoredKeyWhenTheRebuildCannotEvenSignIn() {
        NewApiCatalogGroupKeyEntity stored = activeKeyFor("图片生成", "sk-stored");
        when(keys.findByGroupKey("图片生成")).thenReturn(java.util.Optional.of(stored));
        when(newApi.catalogAccessTokenForProvisioning())
                .thenThrow(new com.hub.backend.infra.newapi.NewApiRejectedException(
                        "Username or password is incorrect", null));

        java.util.Optional<String> rebuilt = service.revokeAndRebuild("图片生成");

        assertTrue(rebuilt.isEmpty());
        // 关键断言：密文还在，状态没被改坏。
        assertTrue(stored.hasKey(), "登录失败时不能清掉本地密文，否则这把 key 就永久没了");
        assertEquals(NewApiCatalogGroupKeyEntity.STATUS_ACTIVE, stored.getStatus(),
                "没拿到 PAT 之前不得改变 key 的状态");
        verify(keys, never()).save(any(NewApiCatalogGroupKeyEntity.class));
    }

    /**
     * 本地已经存着 key 时，即使只读账号凭据被清掉，也照样能用这些 key 探测。
     *
     * <p>{@code isConfigured()} 问的是「能不能新建 key」（依赖账号密码），
     * 而探测只需要「能不能用 key」。用前者一票否决会把「账号密码没了」升级成
     * 「已有 key 也不能用」，同步直接瘫掉。</p>
     */
    @Test
    void probesWithStoredKeysEvenWithoutAnyCatalogCredentials() {
        NewApiProperties properties = new NewApiProperties();
        properties.setEnabled(true);
        properties.setBaseUrl("https://new-api.example");
        properties.setEncryptionKey(Base64.getEncoder().encodeToString(new byte[32]));
        // 刻意不设 catalogUsername/catalogPassword。
        CatalogGroupKeyService noCredentials = new CatalogGroupKeyService(
                newApi, properties, keys, new AesGcmTokenCipher(properties));

        NewApiCatalogGroupKeyEntity stored = activeKeyFor("图片生成", "sk-stored");
        when(keys.findAllByOrderByGroupKeyAsc()).thenReturn(List.of(stored));
        when(keys.findByGroupKey("图片生成")).thenReturn(java.util.Optional.of(stored));

        assertTrue(noCredentials.canProbe(), "有 key 就该能探测，不该被账号密码挡住");
        assertEquals(Map.of("图片生成", "sk-stored"),
                noCredentials.keysByGroup(List.of("图片生成")));
        verify(newApi, never()).catalogAccessTokenForProvisioning();
    }

    private NewApiCatalogGroupKeyEntity activeKeyFor(String group, String plaintext) {
        AesGcmTokenCipher cipher = new AesGcmTokenCipher(encryptingProperties());
        AesGcmTokenCipher.EncryptedToken encrypted = cipher.encrypt(plaintext);
        NewApiCatalogGroupKeyEntity entity = new NewApiCatalogGroupKeyEntity(group, "name-" + group);
        entity.markActive(7L, encrypted.ciphertext(), encrypted.nonce(), encrypted.tag());
        assertNotNull(entity.getKeyCiphertext());
        return entity;
    }

    private static NewApiProperties encryptingProperties() {
        NewApiProperties properties = new NewApiProperties();
        properties.setEncryptionKey(Base64.getEncoder().encodeToString(new byte[32]));
        return properties;
    }
}
