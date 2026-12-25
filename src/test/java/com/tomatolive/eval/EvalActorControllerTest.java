package com.tomatolive.eval;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomatolive.auth.AccountService;
import com.tomatolive.common.ApiException;
import com.tomatolive.common.ErrorCode;
import com.tomatolive.config.TomatoProperties;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/** The eval hook must be indistinguishable from an unknown route unless explicitly enabled. */
class EvalActorControllerTest {

    @Test
    void disabledEvalHookReturnsNotFoundWithoutTouchingAccounts() throws Exception {
        TomatoProperties properties = new TomatoProperties();
        properties.getEval().setEnabled(false);
        AccountService accountService = mock(AccountService.class);
        EvalActorController controller = new EvalActorController(properties, accountService);

        ApiException error = assertThrows(ApiException.class,
                () -> controller.createActors(new ObjectMapper().readTree("{\"role\":\"rider\"}")));

        assertEquals(404, error.getStatus().value());
        assertEquals(ErrorCode.NOT_FOUND, error.getCode());
        verifyNoInteractions(accountService);
    }
}
