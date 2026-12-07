package com.huawei.hisi.service;

import com.huawei.hisi.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MulticaBindingServiceTest {

    private static final String VALID_PAT = "mul_" + "b".repeat(40);

    private MulticaClient multicaClient;
    private UserRepository userRepository;
    private MulticaBindingService service;

    @BeforeEach
    void setUp() {
        multicaClient = mock(MulticaClient.class);
        userRepository = mock(UserRepository.class);
        service = new MulticaBindingService(multicaClient, userRepository);
    }

    @Test
    void bindVerifiesAndStoresHashNotPlaintext() {
        when(multicaClient.verifyPat(VALID_PAT))
                .thenReturn(new MulticaClient.MulticaIdentity("mul-user-1", "a@b.c", "alice"));
        when(userRepository.existsByMulticaUserId("mul-user-1", 2L)).thenReturn(false);

        MulticaBindingService.BindResult result = service.bind(2L, "alice", VALID_PAT);

        assertEquals("mul-user-1", result.multicaUserId());
        String expectedHash = MulticaBindingService.sha256Hex(VALID_PAT);
        verify(userRepository).updateMulticaBinding(2L, "mul-user-1", expectedHash);
        // PAT 明文不得入库：哈希与明文不同，且绝非以明文调用仓储
        assertEquals(false, expectedHash.equals(VALID_PAT));
        verify(multicaClient).verifyPat(VALID_PAT);
    }

    @Test
    void bindRejectsInvalidPat() {
        when(multicaClient.verifyPat(VALID_PAT)).thenReturn(null);
        assertThrows(IllegalArgumentException.class, () -> service.bind(2L, "alice", VALID_PAT));
        verify(userRepository, never()).updateMulticaBinding(anyLong(), anyString(), anyString());
    }

    @Test
    void bindRejectsDuplicateMulticaAccount() {
        when(multicaClient.verifyPat(VALID_PAT))
                .thenReturn(new MulticaClient.MulticaIdentity("mul-user-1", "a@b.c", "alice"));
        when(userRepository.existsByMulticaUserId("mul-user-1", 2L)).thenReturn(true);
        assertThrows(IllegalStateException.class, () -> service.bind(2L, "alice", VALID_PAT));
        verify(userRepository, never()).updateMulticaBinding(anyLong(), anyString(), anyString());
    }

    @Test
    void bindPropagatesUnreachable() {
        when(multicaClient.verifyPat(VALID_PAT))
                .thenThrow(new MulticaClient.MulticaUnreachableException("down"));
        assertThrows(MulticaClient.MulticaUnreachableException.class,
                () -> service.bind(2L, "alice", VALID_PAT));
        verify(userRepository, never()).updateMulticaBinding(anyLong(), anyString(), anyString());
    }

    @Test
    void unbindClearsBinding() {
        service.unbind(2L, "alice");
        verify(userRepository).clearMulticaBinding(2L);
    }

    @Test
    void patShapeCheck() {
        assertEquals(true, MulticaBindingService.looksLikePat(VALID_PAT));
        assertEquals(false, MulticaBindingService.looksLikePat("mul_short"));
        assertEquals(false, MulticaBindingService.looksLikePat(null));
        assertEquals(false, MulticaBindingService.looksLikePat("mat_" + "c".repeat(40)));
    }
}
