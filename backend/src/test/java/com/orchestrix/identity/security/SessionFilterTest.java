package com.orchestrix.identity.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import jakarta.servlet.FilterChain;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.servlet.HandlerExceptionResolver;

class SessionFilterTest {

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    /** A 401 here would make every open page sign its user out during a short database outage. */
    @Test
    void aDatabaseFailureIsReportedAsSuchAndDoesNotSignAnyoneOut() throws Exception {
        SessionStore store = mock(SessionStore.class);
        DataAccessResourceFailureException down = new DataAccessResourceFailureException("down");
        when(store.isOpen(any(), any())).thenThrow(down);
        HandlerExceptionResolver errors = mock(HandlerExceptionResolver.class);
        FilterChain chain = mock(FilterChain.class);
        Jwt jwt = Jwt.withTokenValue("t").header("alg", "HS256").subject("1").jti(UUID.randomUUID().toString()).build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();

        new SessionFilter(store, errors).doFilter(request, response, chain);

        verify(errors).resolveException(request, response, null, down);
        verifyNoInteractions(chain);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNotNull();
    }
}
