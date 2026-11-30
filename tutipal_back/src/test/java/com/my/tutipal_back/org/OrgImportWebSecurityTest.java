package com.my.tutipal_back.org;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;

import jakarta.servlet.Filter;
import jakarta.servlet.http.Cookie;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import com.my.tutipal_back.common.auth.service.AppLoginSuccessHandler;
import com.my.tutipal_back.common.config.SecurityConfig;
import com.my.tutipal_back.common.exception.ApiException;
import com.my.tutipal_back.common.exception.GlobalExceptionHandler;
import com.my.tutipal_back.org.OrgImportDtos.CommitResult;
import com.my.tutipal_back.org.OrgImportDtos.ImportBatch;
import com.my.tutipal_back.org.OrgImportDtos.ImportCounts;
import com.my.tutipal_back.org.OrgImportDtos.ImportKind;
import com.my.tutipal_back.org.OrgImportDtos.ImportStatus;
import com.my.tutipal_back.users.entity.Role;
import com.my.tutipal_back.users.entity.User;
import com.my.tutipal_back.users.service.SocialOAuth2UserService;

/**
 * PT-136 import endpoints over the real SecurityConfig chain (no DB): login required (401), CSRF on writes, 403 from
 * OrgAccess (non ORG_ADMIN / other org) reaches the client, the principal is always the logged-in account, a bad kind
 * never reaches the service, and the template is a UTF-8 CSV attachment.
 */
@SpringJUnitWebConfig(OrgImportWebSecurityTest.Config.class)
class OrgImportWebSecurityTest {

    @Configuration
    @EnableWebMvc
    @EnableWebSecurity
    @Import({SecurityConfig.class, GlobalExceptionHandler.class, OrgImportController.class})
    static class Config {
        @Bean OrgImportService orgImportService() { return mock(OrgImportService.class); }
        @Bean SocialOAuth2UserService oauth() { return mock(SocialOAuth2UserService.class); }
        @Bean AppLoginSuccessHandler loginSuccess() { return mock(AppLoginSuccessHandler.class); }
    }

    private static final ApiException FORBIDDEN = new ApiException(HttpStatus.FORBIDDEN, "이 기관의 관리자만 할 수 있어요");

    @Autowired WebApplicationContext context;
    @Autowired OrgImportService service;
    MockMvc mvc;

    @BeforeEach
    void setUp() {
        reset(service);
        mvc = MockMvcBuilders.webAppContextSetup(context)
                .addFilters(context.getBean("springSecurityFilterChain", Filter.class)).build();
    }

    private static RequestPostProcessor csrf() {
        return request -> {
            request.setCookies(new Cookie("XSRF-TOKEN", "test-csrf"));
            request.addHeader("X-XSRF-TOKEN", "test-csrf");
            return request;
        };
    }

    private static MockHttpSession login(long id, Role role) {
        User user = new User("google", "imp-" + id, "사용자");
        ReflectionTestUtils.setField(user, "id", id);
        ReflectionTestUtils.setField(user, "role", role);
        var principal = SocialOAuth2UserService.principalOf(user);
        var auth = UsernamePasswordAuthenticationToken.authenticated(principal, null, principal.getAuthorities());
        var session = new MockHttpSession();
        session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY,
                new SecurityContextImpl(auth));
        return session;
    }

    private static MockMultipartFile file() {
        return new MockMultipartFile("file", "members.csv", "text/csv",
                "external_id,display_name,role\nS-1,학생,STUDENT\n".getBytes(StandardCharsets.UTF_8));
    }

    private static ImportBatch preview() {
        return new ImportBatch(5, ImportKind.MEMBERS, ImportStatus.PREVIEW, "members.csv", Instant.EPOCH,
                Instant.EPOCH, null, 1, new ImportCounts(1, 0, 0, 0), true, List.of());
    }

    @Test
    void anonymousIsRejectedBeforeTheService() throws Exception {
        mvc.perform(get("/api/orgs/1/admin/imports/5")).andExpect(status().isUnauthorized());
        mvc.perform(multipart("/api/orgs/1/admin/imports").file(file()).param("kind", "MEMBERS").with(csrf()))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/orgs/1/admin/imports/5/commit").with(csrf())).andExpect(status().isUnauthorized());
        verifyNoInteractions(service);
    }

    @Test
    void writesNeedCsrf() throws Exception {
        mvc.perform(multipart("/api/orgs/1/admin/imports").file(file()).param("kind", "MEMBERS")
                .session(login(7L, Role.USER))).andExpect(status().isForbidden());
        mvc.perform(post("/api/orgs/1/admin/imports/5/commit").session(login(7L, Role.USER)))
                .andExpect(status().isForbidden());
        verifyNoInteractions(service);
    }

    @Test
    void nonOrgAdminGets403FromTheService() throws Exception {
        when(service.upload(eq(7L), eq(2L), eq(ImportKind.MEMBERS), any())).thenThrow(FORBIDDEN);
        when(service.commit(7L, 2L, 5L)).thenThrow(FORBIDDEN);
        when(service.get(7L, 2L, 5L)).thenThrow(FORBIDDEN);
        // a system ADMIN still goes through OrgAccess
        when(service.recent(1L, 2L)).thenThrow(FORBIDDEN);
        MockHttpSession user = login(7L, Role.USER);
        mvc.perform(multipart("/api/orgs/2/admin/imports").file(file()).param("kind", "MEMBERS").with(csrf())
                        .session(user))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value("이 기관의 관리자만 할 수 있어요"));
        mvc.perform(post("/api/orgs/2/admin/imports/5/commit").with(csrf()).session(user))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/orgs/2/admin/imports/5").session(user)).andExpect(status().isForbidden());
        mvc.perform(get("/api/orgs/2/admin/imports").session(login(1L, Role.ADMIN)))
                .andExpect(status().isForbidden());
    }

    @Test
    void uploadAndCommitUseTheLoggedInAccount() throws Exception {
        when(service.upload(eq(7L), eq(1L), eq(ImportKind.MEMBERS), any())).thenReturn(preview());
        when(service.commit(7L, 1L, 5L)).thenReturn(new CommitResult(preview(), List.of(), null, List.of()));
        MockHttpSession session = login(7L, Role.USER);
        mvc.perform(multipart("/api/orgs/1/admin/imports?userId=99").file(file()).param("kind", "MEMBERS")
                        .with(csrf()).session(session))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(5))
                .andExpect(jsonPath("$.counts.create").value(1))
                .andExpect(jsonPath("$.committable").value(true));
        mvc.perform(post("/api/orgs/1/admin/imports/5/commit").with(csrf()).session(session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.batch.id").value(5));
        verify(service).upload(eq(7L), eq(1L), eq(ImportKind.MEMBERS), any());
        verify(service).commit(7L, 1L, 5L);
    }

    @Test
    void unknownKindIs400WithoutReachingTheService() throws Exception {
        mvc.perform(multipart("/api/orgs/1/admin/imports").file(file()).param("kind", "ADMINS").with(csrf())
                .session(login(7L, Role.USER))).andExpect(status().isBadRequest());
        verifyNoInteractions(service);
    }

    @Test
    void templateIsACsvAttachment() throws Exception {
        when(service.template(7L, 1L, ImportKind.COURSES)).thenReturn("\uFEFFexternal_id,title\r\n");
        mvc.perform(get("/api/orgs/1/admin/imports/template").param("kind", "COURSES")
                        .session(login(7L, Role.USER)))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "text/csv;charset=UTF-8"))
                .andExpect(header().string("Content-Disposition",
                        "attachment; filename=\"tutipal-courses-template.csv\""))
                .andExpect(content().bytes("\uFEFFexternal_id,title\r\n".getBytes(StandardCharsets.UTF_8)));
    }
}
