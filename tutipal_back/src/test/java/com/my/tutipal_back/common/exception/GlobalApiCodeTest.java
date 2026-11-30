package com.my.tutipal_back.common.exception;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.*;

class GlobalApiCodeTest {
    @RestController
    static class Probe {
        @GetMapping("/probe/{coded}")
        void reject(@PathVariable boolean coded) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "일시 오류", coded ? "VARIANT_DISABLED" : null);
        }
    }
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void keepsLegacyBodyAndOnlyIncludesExplicitCode(boolean coded) throws Exception {
        var result = MockMvcBuilders.standaloneSetup(new Probe()).setControllerAdvice(new GlobalExceptionHandler())
                .build().perform(get("/probe/" + coded))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.status").value(503))
                .andExpect(jsonPath("$.message").value("일시 오류"));
        if (coded) result.andExpect(jsonPath("$.code").value("VARIANT_DISABLED"));
        else result.andExpect(jsonPath("$.code").doesNotExist());
    }
}
